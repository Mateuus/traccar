/*
 * Copyright 2026 RDM Rastreamento
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.api.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.helper.SessionHelper;
import org.traccar.model.ManagedUser;
import org.traccar.model.User;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.LongSupplier;

/**
 * Bloqueio de acesso do cliente (inadimplência, contrato pendente, bloqueio manual).
 *
 * <p><b>Adição da RDM, não existe no upstream.</b> Quem decide é o rdm-core, que grava
 * {@code rdm.access.*} no usuário pelo {@code PUT /api/users/{id}} (como administrador); aqui só
 * se aplica a decisão. Contrato em {@code Docs/Plano-Bloqueio-Acesso.md}, seção 5.
 *
 * <p>Regras:
 * <ul>
 * <li>administrador nunca é bloqueado (é a central, e a conta de serviço também é administradora);
 * <li>usuário com {@code rdm.access.blocked = "true"} é bloqueado com os motivos dele;
 * <li><b>cascata</b>: usuário gerido por uma conta bloqueada também é bloqueado, com o motivo
 * {@value #REASON_PARENT} e {@code inherited = true} (gerente do gerente também conta); os
 * motivos reais da conta principal não vazam para a subconta;
 * <li>link de compartilhamento (usuário temporário cujo e-mail é {@code user:<id do dono>:<objeto>}, ou
 * {@code <e-mail do dono>:<objeto>} nos links anteriores ao upstream fa38e5574)
 * herda o bloqueio do dono, também como {@value #REASON_PARENT} (quem abre o link é terceiro);
 * <li>o mesmo vale para todo compartilhamento do {@code /api/rdm/shares} (link ou login), cujo dono
 * vem do atributo {@code rdm.share.ownerId} ({@link ShareAttributes}).
 * </ul>
 *
 * <p>O atributo do próprio usuário é lido sempre do objeto recebido, então vale na hora. A cascata
 * exige ir ao banco (gestores, dono do link) e fica num cache curto; toda gravação de usuário pela
 * API chama {@link #userUpdated(long)}, que descarta as decisões que dependiam dele e derruba os
 * WebSockets abertos que passaram a estar bloqueados.
 */
@Singleton
public class AccessBlockService {

    private static final Logger LOGGER = LoggerFactory.getLogger(AccessBlockService.class);

    public static final String ERROR = "ACCESS_BLOCKED";

    /** Motivo de quem herda o bloqueio (subconta, link de compartilhamento); o painel lê assim. */
    public static final String REASON_PARENT = "parent";

    /** Prefixo da chave do compartilhamento desde o upstream fa38e5574: {@code user:<id do dono>:}. */
    public static final String SHARE_PREFIX = "user:";

    /** Atributo da sessão HTTP com o id do administrador que entrou como o usuário. */
    public static final String SESSION_IMPERSONATOR = "rdm.impersonatorId";

    static final long CACHE_TIMEOUT = 5 * 60 * 1000;
    static final int MAX_DEPTH = 5;

    public record Decision(boolean blocked, String reasons, boolean inherited, Set<Long> sources, long time) {
    }

    /** Quem recebe o aviso de que o usuário passou a estar bloqueado (o WebSocket aberto). */
    public interface Listener {
        long getUserId();

        void onBlocked(Decision decision);
    }

    private final Storage storage;
    private final Provider<PermissionsService> permissionsServiceProvider;
    private final Map<Long, Decision> cache = new ConcurrentHashMap<>();
    private final Map<Long, Set<Listener>> listeners = new ConcurrentHashMap<>();

    private LongSupplier clock = System::currentTimeMillis;

    @Inject
    public AccessBlockService(Storage storage, Provider<PermissionsService> permissionsServiceProvider) {
        this.storage = storage;
        this.permissionsServiceProvider = permissionsServiceProvider;
    }

    void setClock(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Decisão para o usuário dado; {@code null} quando ele tem acesso.
     *
     * <p>Usa o cache só para a parte que depende de outros usuários; o atributo do próprio
     * usuário vem do objeto, então um bloqueio gravado agora vale já na próxima requisição.
     */
    public Decision check(User user) throws StorageException {
        if (user == null || user.getAdministrator()) {
            return null;
        }
        if (AccessAttributes.isBlocked(user)) {
            return new Decision(true, AccessAttributes.getReasons(user), false, Set.of(user.getId()), now());
        }
        Decision cached = cache.get(user.getId());
        // Bloqueio próprio guardado no cache, mas o atributo já diz que não: o cache está velho.
        if (cached == null || now() - cached.time() > CACHE_TIMEOUT || cached.blocked() && !cached.inherited()) {
            cached = evaluate(user);
        }
        return cached.blocked() ? cached : null;
    }

    /**
     * Decisão para o usuário autenticado na requisição HTTP atual. Reaproveita o usuário que o
     * {@code PermissionsService} da requisição já carregou no login por cookie.
     */
    public Decision checkRequestUser(long userId) throws StorageException {
        return check(permissionsServiceProvider.get().getUser(userId));
    }

    /** Igual a {@link #check(User)}, mas sem exceção: erro de banco libera (registra no log). */
    public Decision checkSafe(User user) {
        try {
            return check(user);
        } catch (StorageException e) {
            LOGGER.warn("Access block check failed", e);
            return null;
        }
    }

    public Decision checkSafe(long userId) {
        try {
            User user = storage.getObject(User.class, new Request(
                    new Columns.All(), new Condition.Equals("id", userId)));
            return check(user);
        } catch (StorageException e) {
            LOGGER.warn("Access block check failed", e);
            return null;
        }
    }

    /** Avaliação completa, sem cache; grava o resultado no cache. */
    public Decision evaluate(User user) throws StorageException {
        Decision decision = evaluate(user, 0, new HashSet<>());
        cache.put(user.getId(), decision);
        return decision;
    }

    private Decision evaluate(User user, int depth, Set<Long> visited) throws StorageException {
        Set<Long> sources = new HashSet<>();
        sources.add(user.getId());
        visited.add(user.getId());
        if (user.getAdministrator()) {
            return new Decision(false, "", false, sources, now());
        }
        if (AccessAttributes.isBlocked(user)) {
            return depth > 0
                    ? new Decision(true, REASON_PARENT, true, sources, now())
                    : new Decision(true, AccessAttributes.getReasons(user), false, sources, now());
        }
        if (depth >= MAX_DEPTH) {
            return new Decision(false, "", false, sources, now());
        }

        User owner = findShareOwner(user);
        if (owner != null && !visited.contains(owner.getId())) {
            Decision decision = evaluate(owner, depth + 1, visited);
            sources.addAll(decision.sources());
            if (decision.blocked()) {
                return new Decision(true, REASON_PARENT, true, sources, now());
            }
        }

        var managers = storage.getObjects(User.class, new Request(
                new Columns.All(),
                new Condition.Permission(User.class, ManagedUser.class, user.getId()).excludeGroups()));
        for (User manager : managers) {
            if (visited.contains(manager.getId())) {
                continue;
            }
            Decision decision = evaluate(manager, depth + 1, visited);
            sources.addAll(decision.sources());
            if (decision.blocked()) {
                return new Decision(true, REASON_PARENT, true, sources, now());
            }
        }
        return new Decision(false, "", false, sources, now());
    }

    /**
     * Id do administrador que entrou como {@code userId} ("entrar como", {@code GET /api/session/{id}})
     * nesta sessão HTTP, ou {@code null}. Só vale se a sessão ainda é do mesmo usuário.
     */
    public static Long getImpersonator(HttpServletRequest request, long userId) {
        HttpSession session = request != null ? request.getSession(false) : null;
        if (session == null) {
            return null;
        }
        Object current = session.getAttribute(SessionHelper.USER_ID_KEY);
        Object impersonator = session.getAttribute(SESSION_IMPERSONATOR);
        if (current instanceof Long currentId && currentId == userId && impersonator instanceof Long id) {
            return id;
        }
        return null;
    }

    /** Sem exceção: erro de banco conta como "não é administrador". */
    public boolean isAdministrator(Long userId) {
        if (userId == null) {
            return false;
        }
        try {
            User user = storage.getObject(User.class, new Request(
                    new Columns.All(), new Condition.Equals("id", userId)));
            return user != null && user.getAdministrator();
        } catch (StorageException e) {
            LOGGER.warn("Access block check failed", e);
            return false;
        }
    }

    /**
     * Dono de um compartilhamento. Primeiro pelo atributo {@code rdm.share.ownerId}
     * ({@link ShareAttributes}, vale para link e login); depois pelo e-mail-chave do usuário
     * temporário dos links do {@code ShareResource}. Dois formatos:
     * o atual ({@code user:<id do dono>:<tipo>:<id>[:nome]}, upstream fa38e5574) e o anterior
     * ({@code <e-mail do dono>:<objeto>[:nome]}), que continua valendo para link já emitido e
     * ainda não migrado pelo {@code ShareResource}.
     */
    private User findShareOwner(User user) throws StorageException {
        long shareOwnerId = ShareAttributes.getOwnerId(user);
        if (shareOwnerId > 0) {
            // Compartilhamento do /api/rdm/shares (link ou login): o atributo manda, não o e-mail.
            return storage.getObject(User.class, new Request(
                    new Columns.All(), new Condition.Equals("id", shareOwnerId)));
        }
        String email = user.getEmail();
        if (!user.getTemporary() || email == null) {
            return null;
        }
        if (email.startsWith(SHARE_PREFIX)) {
            int end = email.indexOf(':', SHARE_PREFIX.length());
            long ownerId;
            try {
                ownerId = Long.parseLong(email.substring(SHARE_PREFIX.length(), end > 0 ? end : email.length()));
            } catch (NumberFormatException e) {
                return null;
            }
            return storage.getObject(User.class, new Request(
                    new Columns.All(), new Condition.Equals("id", ownerId)));
        }
        int separator = email.indexOf(':');
        if (separator <= 0) {
            return null;
        }
        return storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("email", email.substring(0, separator))));
    }

    /**
     * Chamado depois de toda gravação de usuário pela API. Descarta as decisões que dependiam dele
     * (ele próprio, subcontas, links) e reavalia quem está com WebSocket aberto.
     */
    public void userUpdated(long userId) {
        Set<Long> affected = new HashSet<>();
        affected.add(userId);
        cache.forEach((id, decision) -> {
            if (decision.sources().contains(userId)) {
                affected.add(id);
            }
        });
        affected.forEach(cache::remove);
        for (long id : affected) {
            Set<Listener> userListeners = listeners.get(id);
            if (userListeners != null && !userListeners.isEmpty()) {
                Decision decision = checkSafe(id);
                if (decision != null) {
                    userListeners.forEach(listener -> listener.onBlocked(decision));
                }
            }
        }
    }

    public void addListener(Listener listener) {
        listeners.computeIfAbsent(listener.getUserId(), id -> new CopyOnWriteArraySet<>()).add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.computeIfPresent(listener.getUserId(), (id, set) -> {
            set.remove(listener);
            return set.isEmpty() ? null : set;
        });
    }

    private long now() {
        return clock.getAsLong();
    }

}
