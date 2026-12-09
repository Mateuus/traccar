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
package org.traccar.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.traccar.api.resource.AccessBlockFilter;
import org.traccar.api.resource.RdmShareGuardFilter;
import org.traccar.api.security.AccessBlockService;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Erros dos ganchos RDM em filtros de servlet (hoje só o {@link MediaFilter}), com o mesmo corpo JSON
 * curto dos filtros JAX-RS nossos ({@link AccessBlockFilter}, {@link RdmShareGuardFilter}).
 *
 * <p>Não usa {@code sendError}: no Jetty ele troca a resposta pela página HTML de erro padrão. Aqui só
 * status, {@code Content-Type: application/json} e o corpo. Os erros do próprio upstream no
 * {@code MediaFilter} (401, 403 de dispositivo alheio) continuam como estão.
 */
public final class RdmServletError {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private RdmServletError() {
    }

    /** 403 {@code {"error":"ACCESS_BLOCKED","reason":...,"inherited":...}}, igual ao {@code AccessBlockFilter}. */
    public static void accessBlocked(
            HttpServletResponse response, AccessBlockService.Decision decision) throws IOException {
        write(response, HttpServletResponse.SC_FORBIDDEN, AccessBlockFilter.blockedBody(decision));
    }

    /** 404 {@code {"error":"NOT_FOUND"}} (mídia anterior ao corte de histórico do compartilhamento). */
    public static void notFound(HttpServletResponse response) throws IOException {
        write(response, HttpServletResponse.SC_NOT_FOUND, RdmShareGuardFilter.errorBody("NOT_FOUND"));
    }

    static void write(HttpServletResponse response, int status, Map<String, Object> body) throws IOException {
        byte[] data = OBJECT_MAPPER.writeValueAsBytes(body);
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(data.length);
        response.getOutputStream().write(data);
    }

}
