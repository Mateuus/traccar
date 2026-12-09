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
import org.traccar.api.signature.TokenManager;
import org.traccar.broadcast.BroadcastInterface;
import org.traccar.broadcast.BroadcastService;
import org.traccar.helper.LogAction;
import org.traccar.model.BaseModel;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Permission;
import org.traccar.model.RevokedToken;
import org.traccar.model.User;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Regras de servidor dos compartilhamentos ({@code /api/rdm/shares}).
 *
 * <p><b>Adição da RDM, não existe no upstream.</b> Contrato em {@code Docs/Plano-Compartilhamentos.md}.
 *
 * <p><b>"Toda a frota" = espelhar permissões (opção b do plano).</b> O spike de 08/12 mostrou que a
 * opção (a) não existe neste Traccar: {@code tc_user_user} (gestor → gerido) só dá direito sobre o
 * cadastro do gerido ({@code checkUser}); a visibilidade de veículo vem só de {@code tc_user_device}
 * e {@code tc_user_group} ({@code Condition.Permission}), com ou sem {@code userLimit}. Então o
 * derivado {@value ShareAttributes#SCOPE_FLEET} recebe uma cópia das permissões DIRETAS de veículo e
 * de grupo do dono, mantida em dia por três caminhos:
 * <ul>
 * <li>na hora: este serviço ouve {@code invalidatePermission} do {@link BroadcastService}, que todo
 * vínculo feito pela API dispara ({@code POST/DELETE /api/permissions}, criação de veículo);
 * <li>na requisição do próprio derivado, no máximo a cada {@link #RECONCILE_INTERVAL} ms (cobre
 * escrita direta no banco e vínculo que não passa pelo broadcast);
 * <li>ao criar e ao editar o compartilhamento.
 * </ul>
 * Veículo que entra num grupo do dono aparece sozinho (o grupo está espelhado). No escopo
 * {@value ShareAttributes#SCOPE_DEVICES}, a reconciliação só TIRA: veículo que o dono deixou de ver
 * sai também do compartilhamento (veículo transferido não continua visível ao terceiro).
 */
@Singleton
public class RdmShareService implements BroadcastInterface {

    private static final Logger LOGGER = LoggerFactory.getLogger(RdmShareService.class);

    static final long RECONCILE_INTERVAL = TimeUnit.MINUTES.toMillis(1);
    static final long LAST_ACCESS_INTERVAL = TimeUnit.MINUTES.toMillis(10);

    private final Storage storage;
    private final BroadcastService broadcastService;
    private final Provider<PermissionsService> permissionsServiceProvider;
    private final TokenManager tokenManager;
    private final CacheManager cacheManager;
    private final AccessBlockService accessBlockService;
    private final LogAction actionLogger;
    private final Map<Long, Long> lastReconcile = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastAccess = new ConcurrentHashMap<>();

    private LongSupplier clock = System::currentTimeMillis;

    @Inject
    public RdmShareService(
            Storage storage, BroadcastService broadcastService,
            Provider<PermissionsService> permissionsServiceProvider, TokenManager tokenManager,
            CacheManager cacheManager, AccessBlockService accessBlockService, LogAction actionLogger) {
        this.storage = storage;
        this.broadcastService = broadcastService;
        this.permissionsServiceProvider = permissionsServiceProvider;
        this.tokenManager = tokenManager;
        this.cacheManager = cacheManager;
        this.accessBlockService = accessBlockService;
        this.actionLogger = actionLogger;
        broadcastService.registerListener(this);
    }

    /** Usuário autenticado na requisição HTTP atual (o {@code PermissionsService} já o carregou). */
    public User getRequestUser(long userId) throws StorageException {
        return permissionsServiceProvider.get().getUser(userId);
    }

    void setClock(LongSupplier clock) {
        this.clock = clock;
    }

    long now() {
        return clock.getAsLong();
    }

    /**
     * Tira os usuários de compartilhamento de uma listagem de usuários ({@code GET /api/users}, plano
     * §5.6). No banco é uma condição SQL, para o {@code limit/offset} continuar certo; o
     * {@code MemoryStorage} não tem {@code NOT LIKE}, e aí quem chama filtra o resultado em Java.
     */
    public static void hideShares(Storage storage, List<Condition> conditions, boolean hide) {
        if (hide && storage instanceof DatabaseStorage) {
            conditions.add(new Condition.Compare(
                    "COALESCE(attributes, '')", "NOT LIKE", "%" + ShareAttributes.OWNER_JSON + "%"));
        }
    }

    /** Compartilhamentos novos (com {@code rdm.share.ownerId}) do dono. */
    public List<User> findShares(long ownerId) throws StorageException {
        var result = new ArrayList<User>();
        // no banco, LIKE no JSON de attributes (e o filtro exato abaixo); o MemoryStorage não tem JSON
        Condition condition = storage instanceof DatabaseStorage
                ? new Condition.Contains(List.of("attributes"), ShareAttributes.OWNER_JSON + ownerId) : null;
        for (User user : storage.getObjects(User.class, new Request(new Columns.All(), condition))) {
            if (ShareAttributes.getOwnerId(user) == ownerId) {
                result.add(user);
            }
        }
        return result;
    }

    /**
     * Links do {@code ShareResource} (sem {@code rdm.share.ownerId}) do dono, pelo e-mail-chave:
     * {@code user:<id>:...} (upstream fa38e5574) ou {@code <e-mail do dono>:...} (anterior).
     */
    public List<User> findLegacyShares(User owner) throws StorageException {
        var result = new ArrayList<User>();
        var prefixes = new ArrayList<String>();
        prefixes.add(AccessBlockService.SHARE_PREFIX + owner.getId() + ":");
        if (owner.getEmail() != null && !owner.getEmail().isEmpty()) {
            prefixes.add(owner.getEmail().toLowerCase(Locale.ROOT) + ":");
        }
        Set<Long> seen = new HashSet<>();
        for (String prefix : prefixes) {
            for (User user : storage.getObjects(User.class, new Request(
                    new Columns.All(), new Condition.Contains(List.of("email"), prefix)))) {
                String email = user.getEmail();
                if (user.getTemporary() && !ShareAttributes.isShare(user) && email != null
                        && email.toLowerCase(Locale.ROOT).startsWith(prefix)
                        && (prefix.startsWith(AccessBlockService.SHARE_PREFIX)
                        || !email.startsWith(AccessBlockService.SHARE_PREFIX))
                        && seen.add(user.getId())) {
                    result.add(user);
                }
            }
        }
        return result;
    }

    public static boolean isExpired(User share, long now) {
        return share.getExpirationTime() != null && share.getExpirationTime().getTime() <= now;
    }

    /** Ativos = não expirados, novos e antigos. */
    public int countActive(User owner, long excludeId) throws StorageException {
        long now = now();
        int count = 0;
        for (User share : findShares(owner.getId())) {
            if (share.getId() != excludeId && !isExpired(share, now)) {
                count++;
            }
        }
        for (User share : findLegacyShares(owner)) {
            if (share.getId() != excludeId && !isExpired(share, now)) {
                count++;
            }
        }
        return count;
    }

    /** Limite do plano §6: {@code rdm.share.limit} no dono, senão o número de veículos que ele vê. */
    public int getLimit(User owner) throws StorageException {
        Object value = owner.getAttributes().get(ShareAttributes.KEY_LIMIT);
        if (value != null) {
            try {
                return value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString().trim());
            } catch (NumberFormatException e) {
                LOGGER.warn("Invalid {} on user {}", ShareAttributes.KEY_LIMIT, owner.getId());
            }
        }
        return storage.getObjects(Device.class, new Request(
                new Columns.Include("id"), new Condition.Permission(User.class, owner.getId(), Device.class))).size();
    }

    public boolean ownerSeesDevice(long ownerId, long deviceId) throws StorageException {
        return storage.getObject(Device.class, new Request(
                new Columns.Include("id"),
                new Condition.And(
                        new Condition.Equals("id", deviceId),
                        new Condition.Permission(User.class, ownerId, Device.class)))) != null;
    }

    private Set<Long> directPermissions(long userId, Class<? extends BaseModel> clazz) throws StorageException {
        Set<Long> result = new HashSet<>();
        for (Permission permission : storage.getPermissions(List.of(new Permission(User.class, userId, clazz, 0)))) {
            if (permission.getOwnerId() == userId) {
                result.add(permission.getPropertyId());
            }
        }
        return result;
    }

    /** Ids dos veículos ligados DIRETAMENTE ao compartilhamento (escopo "devices"). */
    public Set<Long> getDeviceIds(User share) throws StorageException {
        return directPermissions(share.getId(), Device.class);
    }

    public void link(long userId, Class<? extends BaseModel> clazz, long id, boolean link) throws Exception {
        Permission permission = new Permission(User.class, userId, clazz, id);
        if (link) {
            storage.addPermission(permission);
        } else {
            storage.removePermission(permission);
        }
        broadcastService.invalidatePermission(true, User.class, userId, clazz, id, link);
    }

    /** Deixa as permissões diretas de {@code clazz} do usuário iguais a {@code wanted}. */
    public void setPermissions(long userId, Class<? extends BaseModel> clazz, Set<Long> wanted) throws Exception {
        Set<Long> current = directPermissions(userId, clazz);
        for (long id : wanted) {
            if (!current.contains(id)) {
                link(userId, clazz, id, true);
            }
        }
        for (long id : current) {
            if (!wanted.contains(id)) {
                link(userId, clazz, id, false);
            }
        }
    }

    /**
     * Acerta as permissões do compartilhamento com as do dono. "fleet": cópia das diretas de veículo e
     * de grupo do dono. "devices": tira o veículo que o dono não vê mais, e qualquer grupo.
     */
    public void reconcile(User share) throws Exception {
        long ownerId = ShareAttributes.getOwnerId(share);
        if (ownerId <= 0) {
            return;
        }
        lastReconcile.put(share.getId(), now());
        if (ShareAttributes.isFleet(share)) {
            setPermissions(share.getId(), Device.class, directPermissions(ownerId, Device.class));
            setPermissions(share.getId(), Group.class, directPermissions(ownerId, Group.class));
        } else {
            Set<Long> keep = new HashSet<>();
            for (long deviceId : directPermissions(share.getId(), Device.class)) {
                if (ownerSeesDevice(ownerId, deviceId)) {
                    keep.add(deviceId);
                }
            }
            setPermissions(share.getId(), Device.class, keep);
            setPermissions(share.getId(), Group.class, Set.of());
        }
    }

    /** Reconciliação no caminho da requisição do derivado, com intervalo mínimo; nunca derruba a requisição. */
    public void reconcileThrottled(User share) {
        Long last = lastReconcile.get(share.getId());
        if (last != null && now() - last < RECONCILE_INTERVAL) {
            return;
        }
        try {
            reconcile(share);
        } catch (Exception e) {
            LOGGER.warn("Share permission reconcile failed", e);
        }
    }

    /**
     * Grava {@code rdm.share.lastAccess} no máximo a cada {@link #LAST_ACCESS_INTERVAL} ms. Escrita só da
     * coluna {@code attributes}, relida do banco na hora para não desfazer uma edição do dono, e sem
     * invalidar cache (o atributo só é lido pela listagem, que vai ao banco).
     */
    public void touchLastAccess(long shareId) {
        long now = now();
        Long last = lastAccess.get(shareId);
        if (last != null && now - last < LAST_ACCESS_INTERVAL) {
            return;
        }
        lastAccess.put(shareId, now);
        try {
            User share = storage.getObject(User.class, new Request(
                    new Columns.All(), new Condition.Equals("id", shareId)));
            if (share == null || !ShareAttributes.isShare(share)) {
                return;
            }
            Date stored = ShareAttributes.getDate(share, ShareAttributes.KEY_LAST_ACCESS);
            if (stored != null && now - stored.getTime() < LAST_ACCESS_INTERVAL) {
                return;
            }
            share.getAttributes().put(ShareAttributes.KEY_LAST_ACCESS, ShareAttributes.formatDate(new Date(now)));
            storage.updateObject(share, new Request(
                    new Columns.Include("attributes"), new Condition.Equals("id", shareId)));
        } catch (StorageException e) {
            LOGGER.warn("Share last access update failed", e);
        }
    }

    /** Esquece o estado em memória de um compartilhamento apagado. */
    public void forget(long shareId) {
        lastReconcile.remove(shareId);
        lastAccess.remove(shareId);
    }

    /** Revoga o token do link (sessões e WebSockets abertos com ele caem). */
    public void revokeToken(User share) throws Exception {
        Object value = share.getAttributes().get(ShareAttributes.KEY_TOKEN_ID);
        long tokenId = 0;
        if (value instanceof Number number) {
            tokenId = number.longValue();
        } else if (share.getString(ShareAttributes.KEY_TOKEN) != null) {
            tokenId = tokenManager.decodeToken(share.getString(ShareAttributes.KEY_TOKEN)).getId();
        }
        if (tokenId != 0 && storage.getObject(RevokedToken.class, new Request(
                new Columns.All(), new Condition.Equals("id", tokenId))) == null) {
            RevokedToken revokedToken = new RevokedToken();
            revokedToken.setId(tokenId);
            storage.addObject(revokedToken, new Request(new Columns.Include("id")));
            broadcastService.invalidateObject(true, RevokedToken.class, tokenId, ObjectOperation.ADD);
        }
    }

    /**
     * Apaga um compartilhamento (novo ou link antigo do {@code ShareResource}): revoga o token do link,
     * apaga o usuário (as permissões caem junto), derruba sessões e WebSockets e registra a ação em
     * nome de {@code actorId}. Não confere permissão: quem chama já conferiu.
     */
    public void removeShare(HttpServletRequest request, long actorId, User share) throws Exception {
        if (ShareAttributes.isLink(share)) {
            revokeToken(share);
        }
        storage.removeObject(User.class, new Request(new Condition.Equals("id", share.getId())));
        cacheManager.invalidateObject(true, User.class, share.getId(), ObjectOperation.DELETE);
        accessBlockService.userUpdated(share.getId());
        forget(share.getId());
        actionLogger.remove(request, actorId, User.class, share.getId());
    }

    /**
     * Cascata do {@code DELETE /api/users/{id}}: apaga os compartilhamentos do dono que acabou de sair
     * ({@code rdm.share.ownerId}, link e login, e os links antigos do {@code ShareResource}, achados
     * pelo e-mail-chave). Sem isso o derivado ficava órfão no banco, com as permissões de veículo
     * copiadas do dono e o link ainda válido.
     *
     * <p>Roda depois da exclusão do dono, que já passou pela checagem de permissão (administrador,
     * gestor do dono ou ele mesmo); os derivados não são geridos por ninguém, por isso não há checagem
     * aqui. {@code owner} é a linha lida antes da exclusão — {@code null} se não existia, e aí só os
     * derivados pelo atributo saem (assim o administrador limpa órfãos antigos repetindo o DELETE do
     * dono). Nunca lança: a conta do dono já foi apagada, e erro aqui devolveria falha para uma
     * exclusão que deu certo; cada falha vai para o log.
     *
     * @return ids dos compartilhamentos apagados
     */
    public List<Long> removeOwnerShares(HttpServletRequest request, long actorId, long ownerId, User owner) {
        var removed = new ArrayList<Long>();
        if (ownerId <= 0) {
            return removed;
        }
        var shares = new ArrayList<User>();
        try {
            shares.addAll(findShares(ownerId));
            if (owner != null && owner.getId() == ownerId) {
                shares.addAll(findLegacyShares(owner));
            }
        } catch (StorageException e) {
            LOGGER.warn("Owner shares lookup failed for user {}", ownerId, e);
            return removed;
        }
        for (User share : shares) {
            try {
                removeShare(request, actorId, share);
                removed.add(share.getId());
            } catch (Exception e) {
                LOGGER.warn("Owner share remove failed for user {}", share.getId(), e);
            }
        }
        return removed;
    }

    /**
     * Vínculo de veículo ou grupo de um usuário mudou pela API. Se ele é dono de compartilhamentos,
     * acerta os derivados na hora ("fleet" ganha e perde; "devices" só perde).
     */
    @Override
    public <T1 extends BaseModel, T2 extends BaseModel> void invalidatePermission(
            boolean local, Class<T1> clazz1, long id1, Class<T2> clazz2, long id2, boolean link) {
        if (!clazz1.equals(User.class) || !clazz2.equals(Device.class) && !clazz2.equals(Group.class)) {
            return;
        }
        try {
            for (User share : findShares(id1)) {
                if (link && !ShareAttributes.isFleet(share)) {
                    continue;
                }
                reconcile(share);
            }
        } catch (Exception e) {
            LOGGER.warn("Share permission propagation failed", e);
        }
    }

}
