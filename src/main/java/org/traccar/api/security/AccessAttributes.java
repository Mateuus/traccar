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

import org.traccar.model.User;

import java.util.Map;

/**
 * Atributos de usuário que só o administrador (na prática, o rdm-core) pode escrever.
 *
 * <p><b>Adição da RDM, não existe no upstream.</b> O {@code PUT /api/users/{id}} do Traccar deixa o
 * próprio usuário (e o gerente dele) regravar o mapa {@code attributes} inteiro: o
 * {@code checkUserUpdate} só confere campos de coluna (admin, limites, readonly, disabled…), nunca
 * atributos. Sem esta proteção, o cliente bloqueado se desbloquearia sozinho mandando
 * {@code "rdm.access.blocked": "false"} — e o mesmo vale para os avisos {@code tarkan.msg.*}.
 *
 * <p>A regra é preservar, não recusar: quem não é administrador pode mandar o usuário inteiro de
 * volta (é o que o painel faz ao salvar preferências), e as chaves protegidas saem do banco como
 * estavam, qualquer que seja o valor enviado — inclusive se a chave foi omitida (remoção).
 */
public final class AccessAttributes {

    public static final String PREFIX = "rdm.access.";
    public static final String KEY_BLOCKED = PREFIX + "blocked";
    public static final String KEY_REASONS = PREFIX + "reasons";

    /** Avisos do Tarkan; mesmo problema de vazamento, mesma proteção. */
    public static final String PREFIX_TARKAN_MSG = "tarkan.msg.";

    private AccessAttributes() {
    }

    /** Também os do compartilhamento ({@link ShareAttributes}): o derivado não se altera, o dono não forja um. */
    public static boolean isProtected(String key) {
        return key != null && (key.startsWith(PREFIX) || key.startsWith(PREFIX_TARKAN_MSG))
                || ShareAttributes.isProtected(key);
    }

    public static boolean isBlocked(User user) {
        Object value = user.getAttributes().get(KEY_BLOCKED);
        return value != null && "true".equalsIgnoreCase(value.toString().trim());
    }

    public static String getReasons(User user) {
        Object value = user.getAttributes().get(KEY_REASONS);
        return value != null ? value.toString() : "";
    }

    /**
     * Faz as chaves protegidas de {@code after} ficarem iguais às de {@code before}.
     *
     * @param before usuário como está no banco; {@code null} na criação (as chaves só saem)
     * @param after usuário recebido do cliente, alterado no lugar
     */
    public static void preserve(User before, User after) {
        Map<String, Object> attributes = after.getAttributes();
        attributes.keySet().removeIf(AccessAttributes::isProtected);
        if (before != null) {
            before.getAttributes().forEach((key, value) -> {
                if (isProtected(key)) {
                    attributes.put(key, value);
                }
            });
        }
    }

}
