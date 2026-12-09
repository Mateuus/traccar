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

import org.traccar.helper.DateUtil;
import org.traccar.model.User;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;

/**
 * Atributos do usuário derivado de um compartilhamento ({@code /api/rdm/shares}).
 *
 * <p><b>Adição da RDM, não existe no upstream.</b> Contrato em {@code Docs/Plano-Compartilhamentos.md},
 * seção 3. Link e login são o mesmo objeto: um usuário marcado com {@value #KEY_OWNER}. Todas as
 * chaves {@code rdm.share.*} (e {@value #KEY_TOKEN}) são protegidas por {@link AccessAttributes}: só
 * o administrador ou o próprio recurso grava.
 */
public final class ShareAttributes {

    public static final String PREFIX = "rdm.share.";

    /** Id do dono. É o que identifica um compartilhamento, não o e-mail-chave. */
    public static final String KEY_OWNER = PREFIX + "ownerId";
    /** {@value #MODE_LINK} ou {@value #MODE_LOGIN}. */
    public static final String KEY_MODE = PREFIX + "mode";
    /** {@value #SCOPE_DEVICES} ou {@value #SCOPE_FLEET}. */
    public static final String KEY_SCOPE = PREFIX + "scope";
    /** ISO-8601; ausente = vê todo o histórico. */
    public static final String KEY_HISTORY_FROM = PREFIX + "historyFrom";
    /** ISO-8601, gravado no máximo a cada 10 minutos. */
    public static final String KEY_LAST_ACCESS = PREFIX + "lastAccess";
    /** ISO-8601 da criação. */
    public static final String KEY_CREATED_AT = PREFIX + "createdAt";
    /** Id do token atual do link (para revogar ao gerar outro). */
    public static final String KEY_TOKEN_ID = PREFIX + "tokenId";
    /** No DONO: sobrepõe o limite padrão (= número de veículos dele). */
    public static final String KEY_LIMIT = PREFIX + "limit";
    /** Token atual do link; a chave já existia no {@code ShareResource}. */
    public static final String KEY_TOKEN = "rdm.shareToken";

    public static final String MODE_LINK = "link";
    public static final String MODE_LOGIN = "login";
    public static final String SCOPE_DEVICES = "devices";
    public static final String SCOPE_FLEET = "fleet";

    /** Trecho do JSON de {@code attributes} que só existe em usuário derivado (busca por SQL). */
    public static final String OWNER_JSON = "\"" + KEY_OWNER + "\":";

    private ShareAttributes() {
    }

    public static boolean isProtected(String key) {
        return key != null && (key.startsWith(PREFIX) || key.equals(KEY_TOKEN));
    }

    /** Id do dono, ou 0 se o usuário não é um compartilhamento novo. */
    public static long getOwnerId(User user) {
        Object value = user != null ? user.getAttributes().get(KEY_OWNER) : null;
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(value.toString().trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    public static boolean isShare(User user) {
        return getOwnerId(user) > 0;
    }

    public static boolean isLink(User user) {
        return isShare(user) && MODE_LINK.equals(user.getString(KEY_MODE));
    }

    public static boolean isFleet(User user) {
        return isShare(user) && SCOPE_FLEET.equals(user.getString(KEY_SCOPE));
    }

    public static Date getDate(User user, String key) {
        return parseDate(user.getString(key));
    }

    public static Date getHistoryFrom(User user) {
        return isShare(user) ? getDate(user, KEY_HISTORY_FROM) : null;
    }

    public static Date parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return DateUtil.parseDate(value.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Sempre em UTC com "Z": não tem "+", que vira espaço numa query string. */
    public static String formatDate(Date date) {
        return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(date.getTime()));
    }

}
