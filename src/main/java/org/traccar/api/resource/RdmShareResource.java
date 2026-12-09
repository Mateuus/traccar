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
package org.traccar.api.resource;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.traccar.api.BaseResource;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.RdmShareService;
import org.traccar.api.security.ServiceAccountUser;
import org.traccar.api.security.ShareAttributes;
import org.traccar.api.signature.TokenManager;
import org.traccar.api.signature.TokenPurpose;
import org.traccar.broadcast.BroadcastService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.DateUtil;
import org.traccar.helper.LogAction;
import org.traccar.model.Device;
import org.traccar.model.ObjectOperation;
import org.traccar.model.RevokedToken;
import org.traccar.model.User;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.DatabaseStorage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Compartilhamentos nomeados: link (sem senha) ou login (e-mail e senha) para um terceiro ver um,
 * vários ou todos os veículos do dono.
 *
 * <p><b>Adição da RDM, não existe no upstream.</b> Contrato em {@code Docs/Plano-Compartilhamentos.md}
 * (seção 4). O {@code ShareResource} do upstream fica como está; esta é a API que o painel usa.
 *
 * <p>Cada compartilhamento é um usuário derivado do dono, marcado com {@code rdm.share.*}
 * ({@link ShareAttributes}). Sempre {@code readonly}, {@code deviceReadonly}, {@code userLimit = 0} e
 * {@code deviceLimit = 0}. O que ele não pode fazer além disso fica no {@link RdmShareGuardFilter}; o
 * corte de histórico, no {@link RdmShareHistoryFilter}; "toda a frota" e a reconciliação de
 * permissões, no {@link RdmShareService}.
 *
 * <p>Só enxerga compartilhamentos do usuário da sessão; o administrador usa {@code ?userId=} para
 * agir em nome de um cliente. Os links do {@code ShareResource} (sem {@code rdm.share.ownerId})
 * aparecem na lista como {@code legacy: true} e podem ser apagados, não editados.
 */
@Path("rdm/shares")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class RdmShareResource extends BaseResource {

    /** Validade do token de link: a validade real é a do usuário (ver {@link #issueToken}). */
    static final long TOKEN_LIFETIME = TimeUnit.DAYS.toMillis(3650);

    static final int MIN_PASSWORD = 8;
    static final int MAX_NAME = 128;

    private static final int UNPROCESSABLE = 422;

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Preferências do dono copiadas para o derivado, para a tela abrir igual. */
    private static final List<String> COPIED_ATTRIBUTES = List.of(
            "speedUnit", "distanceUnit", "altitudeUnit", "volumeUnit", "timezone");

    @Inject
    private Config config;

    @Inject
    private TokenManager tokenManager;

    @Inject
    private CacheManager cacheManager;

    @Inject
    private BroadcastService broadcastService;

    @Inject
    private RdmShareService shareService;

    @Inject
    private AccessBlockService accessBlockService;

    @Inject
    private LogAction actionLogger;

    @Context
    private HttpServletRequest request;

    /**
     * Corpo de POST e PUT. No PUT só muda o que veio: por isso cada setter marca presença (o Jackson
     * chama o setter também para {@code null} explícito, que em {@code expiration} quer dizer "sem
     * validade").
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ShareRequest {

        private String name;
        private String mode;
        private String scope;
        private List<Long> deviceIds;
        private Date expiration;
        private boolean expirationSet;
        private String historyFrom;
        private Boolean allowReports;
        private Boolean allowCommands;
        private String email;
        private String password;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }

        public String getScope() {
            return scope;
        }

        public void setScope(String scope) {
            this.scope = scope;
        }

        public List<Long> getDeviceIds() {
            return deviceIds;
        }

        public void setDeviceIds(List<Long> deviceIds) {
            this.deviceIds = deviceIds;
        }

        public Date getExpiration() {
            return expiration;
        }

        public void setExpiration(Date expiration) {
            this.expiration = expiration;
            this.expirationSet = true;
        }

        public boolean hasExpiration() {
            return expirationSet;
        }

        public String getHistoryFrom() {
            return historyFrom;
        }

        public void setHistoryFrom(String historyFrom) {
            this.historyFrom = historyFrom;
        }

        public Boolean getAllowReports() {
            return allowReports;
        }

        public void setAllowReports(Boolean allowReports) {
            this.allowReports = allowReports;
        }

        public Boolean getAllowCommands() {
            return allowCommands;
        }

        public void setAllowCommands(Boolean allowCommands) {
            this.allowCommands = allowCommands;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(String email) {
            this.email = email;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }

    /** Um compartilhamento como a tela vê. DTO próprio: o {@code User} tem hash, salt e afins. */
    public record ShareInfo(
            long id, String name, String mode, String scope, List<Long> deviceIds, Date expiration,
            Date historyFrom, boolean allowReports, boolean allowCommands, String token, String email,
            Date lastAccess, boolean expired, Date createdAt, boolean legacy) {
    }

    private static WebApplicationException error(int status, String message) {
        return new WebApplicationException(message, Response.status(status).build());
    }

    private static WebApplicationException badRequest(String message) {
        return error(Response.Status.BAD_REQUEST.getStatusCode(), message);
    }

    private static WebApplicationException forbidden(String message) {
        return error(Response.Status.FORBIDDEN.getStatusCode(), message);
    }

    private static WebApplicationException notFound() {
        return error(Response.Status.NOT_FOUND.getStatusCode(), "Share not found");
    }

    /** Dono: o usuário da sessão, ou o {@code ?userId=} se quem chama é administrador. */
    private User resolveOwner(long userId) throws StorageException {
        User current = permissionsService.getUser(getUserId());
        User owner = current;
        if (userId > 0 && userId != current.getId()) {
            if (!current.getAdministrator()) {
                throw forbidden("Administrator access required");
            }
            owner = storage.getObject(User.class, new Request(
                    new Columns.All(), new Condition.Equals("id", userId)));
            if (owner == null) {
                throw error(Response.Status.NOT_FOUND.getStatusCode(), "User not found");
            }
        }
        if (owner instanceof ServiceAccountUser) {
            throw badRequest("userId is required for the service account");
        }
        if (owner.getTemporary() || ShareAttributes.isShare(owner)) {
            throw forbidden("Share users cannot manage shares");
        }
        return owner;
    }

    private void checkCanShare(User owner) throws StorageException {
        if (permissionsService.getServer().getBoolean(Keys.DEVICE_SHARE_DISABLE.getKey())) {
            throw forbidden("Sharing is disabled");
        }
        if (owner.getReadonly()) {
            throw forbidden("Readonly user cannot share");
        }
    }

    private boolean ownerCanCommand(User owner) throws StorageException {
        return !owner.getLimitCommands() && !permissionsService.getServer().getLimitCommands()
                && config.getBoolean(Keys.WEB_SHARE_DEVICE_COMMANDS);
    }

    private boolean ownerCanReport(User owner) throws StorageException {
        return !owner.getDisableReports() && !permissionsService.getServer().getDisableReports()
                && config.getBoolean(Keys.WEB_SHARE_DEVICE_REPORTS);
    }

    private User findOwnShare(User owner, long id) throws StorageException {
        User share = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        if (share == null || ShareAttributes.getOwnerId(share) != owner.getId()) {
            throw notFound();
        }
        return share;
    }

    private ShareInfo toInfo(User share, boolean legacy) throws StorageException {
        boolean link = legacy || ShareAttributes.isLink(share);
        boolean fleet = !legacy && ShareAttributes.isFleet(share);
        List<Long> deviceIds = fleet ? List.of() : shareService.getDeviceIds(share).stream().sorted().toList();
        return new ShareInfo(
                share.getId(), share.getName(),
                link ? ShareAttributes.MODE_LINK : ShareAttributes.MODE_LOGIN,
                fleet ? ShareAttributes.SCOPE_FLEET : ShareAttributes.SCOPE_DEVICES,
                deviceIds, share.getExpirationTime(),
                legacy ? null : ShareAttributes.getDate(share, ShareAttributes.KEY_HISTORY_FROM),
                !share.getDisableReports(), !share.getLimitCommands(),
                link ? share.getString(ShareAttributes.KEY_TOKEN) : null,
                link ? null : share.getEmail(),
                ShareAttributes.getDate(share, ShareAttributes.KEY_LAST_ACCESS),
                RdmShareService.isExpired(share, System.currentTimeMillis()),
                ShareAttributes.getDate(share, ShareAttributes.KEY_CREATED_AT),
                legacy);
    }

    @GET
    public List<ShareInfo> get(@QueryParam("userId") long userId) throws StorageException {
        User owner = resolveOwner(userId);
        var result = new ArrayList<ShareInfo>();
        for (User share : shareService.findShares(owner.getId())) {
            result.add(toInfo(share, false));
        }
        for (User share : shareService.findLegacyShares(owner)) {
            result.add(toInfo(share, true));
        }
        result.sort(Comparator.comparing(ShareInfo::id).reversed());
        return result;
    }

    private static String normalizeName(String name) {
        String value = name != null ? name.trim() : "";
        if (value.isEmpty() || value.length() > MAX_NAME) {
            throw badRequest("Name is required (up to " + MAX_NAME + " characters)");
        }
        return value;
    }

    /** {@code "share_start"} (ou ausente) = {@code start}; {@code "all"} = sem corte; senão ISO-8601. */
    private static Date parseHistoryFrom(String value, Date start) {
        if (value == null || value.isBlank() || value.equals("share_start")) {
            return start;
        }
        if (value.equals("all")) {
            return null;
        }
        Date date = ShareAttributes.parseDate(value);
        if (date == null) {
            throw badRequest("Invalid historyFrom");
        }
        return date;
    }

    private Set<Long> checkDevices(User owner, List<Long> deviceIds) throws StorageException {
        if (deviceIds == null || deviceIds.isEmpty()) {
            throw badRequest("deviceIds is required for scope devices");
        }
        Set<Long> result = new LinkedHashSet<>();
        for (Long deviceId : deviceIds) {
            if (deviceId == null || !shareService.ownerSeesDevice(owner.getId(), deviceId)) {
                throw forbidden("Device not found or no permission");
            }
            result.add(deviceId);
        }
        return result;
    }

    private String checkEmail(String value, long excludeId) throws StorageException {
        String email = value != null ? value.trim().toLowerCase(Locale.ROOT) : "";
        if (email.isEmpty() || !email.contains("@") || email.contains(":") || email.length() > MAX_NAME) {
            throw badRequest("Invalid email");
        }
        // login também: o LoginService procura por e-mail e depois por login. O MemoryStorage não
        // compara coluna nula, então lá só o e-mail é conferido.
        for (String column : storage instanceof DatabaseStorage ? List.of("email", "login") : List.of("email")) {
            User existing = storage.getObject(User.class, new Request(
                    new Columns.Include("id"), new Condition.Equals(column, email)));
            if (existing != null && existing.getId() != excludeId) {
                throw error(Response.Status.CONFLICT.getStatusCode(), "Email already in use");
            }
        }
        return email;
    }

    private static void checkPassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD) {
            throw badRequest("Password must have at least " + MIN_PASSWORD + " characters");
        }
    }

    private void checkLimit(User owner, long excludeId) throws StorageException {
        int limit = shareService.getLimit(owner);
        if (shareService.countActive(owner, excludeId) >= limit) {
            throw error(UNPROCESSABLE, "Share limit reached (" + limit + ")");
        }
    }

    /**
     * Token do link. A validade do link é a do USUÁRIO (conferida em toda requisição e no WebSocket);
     * o token em si dura {@link #TOKEN_LIFETIME}. Assim mudar a validade não muda o link, e "sem
     * validade" não morre nos 7 dias padrão do {@code TokenManager}. Encerrar = revogar o token
     * ({@link #regenerateToken}) ou apagar o usuário.
     */
    private void issueToken(User share) throws Exception {
        String token = tokenManager.generateToken(
                share.getId(), new Date(System.currentTimeMillis() + TOKEN_LIFETIME), TokenPurpose.ACCESS);
        share.getAttributes().put(ShareAttributes.KEY_TOKEN, token);
        share.getAttributes().put(ShareAttributes.KEY_TOKEN_ID, tokenManager.decodeToken(token).getId());
    }

    private static void copyPreferences(User owner, User share) {
        share.setMap(owner.getMap());
        share.setLatitude(owner.getLatitude());
        share.setLongitude(owner.getLongitude());
        share.setZoom(owner.getZoom());
        share.setCoordinateFormat(owner.getCoordinateFormat());
        share.setPoiLayer(owner.getPoiLayer());
        for (String key : COPIED_ATTRIBUTES) {
            Object value = owner.getAttributes().get(key);
            if (value != null) {
                share.getAttributes().put(key, value);
            }
        }
    }

    private void setHistoryFrom(User share, Date historyFrom) {
        if (historyFrom != null) {
            share.getAttributes().put(ShareAttributes.KEY_HISTORY_FROM, ShareAttributes.formatDate(historyFrom));
        } else {
            share.getAttributes().remove(ShareAttributes.KEY_HISTORY_FROM);
        }
    }

    @POST
    public Response add(ShareRequest body, @QueryParam("userId") long userId) throws Exception {
        if (body == null) {
            throw badRequest("Body is required");
        }
        User owner = resolveOwner(userId);
        checkCanShare(owner);

        String name = normalizeName(body.getName());
        String mode = body.getMode() != null ? body.getMode() : ShareAttributes.MODE_LINK;
        if (!mode.equals(ShareAttributes.MODE_LINK) && !mode.equals(ShareAttributes.MODE_LOGIN)) {
            throw badRequest("Invalid mode");
        }
        boolean link = mode.equals(ShareAttributes.MODE_LINK);
        String scope = body.getScope() != null ? body.getScope() : ShareAttributes.SCOPE_DEVICES;
        if (!scope.equals(ShareAttributes.SCOPE_DEVICES) && !scope.equals(ShareAttributes.SCOPE_FLEET)) {
            throw badRequest("Invalid scope");
        }
        Set<Long> deviceIds = scope.equals(ShareAttributes.SCOPE_DEVICES)
                ? checkDevices(owner, body.getDeviceIds()) : Set.of();

        Date now = new Date();
        Date expiration = body.getExpiration();
        if (expiration != null && !expiration.after(now)) {
            throw badRequest("Expiration must be in the future");
        }
        expiration = DateUtil.min(expiration, owner.getExpirationTime());
        Date historyFrom = parseHistoryFrom(body.getHistoryFrom(), now);

        boolean allowCommands = !link && Boolean.TRUE.equals(body.getAllowCommands());
        if (allowCommands && !ownerCanCommand(owner)) {
            throw forbidden("Commands not allowed for this user");
        }
        boolean allowReports = !Boolean.FALSE.equals(body.getAllowReports()) && ownerCanReport(owner);

        String email;
        if (link) {
            byte[] key = new byte[8];
            RANDOM.nextBytes(key);
            email = AccessBlockService.SHARE_PREFIX + owner.getId() + ":share:" + HexFormat.of().formatHex(key);
        } else {
            email = checkEmail(body.getEmail(), 0);
            checkPassword(body.getPassword());
        }

        checkLimit(owner, 0);

        User share = new User();
        share.setName(name);
        share.setEmail(email);
        share.setTemporary(link);
        share.setReadonly(true);
        share.setDeviceReadonly(true);
        share.setUserLimit(0);
        share.setDeviceLimit(0);
        share.setFixedEmail(true);
        share.setLimitCommands(!allowCommands);
        share.setDisableReports(!allowReports);
        share.setExpirationTime(expiration);
        copyPreferences(owner, share);
        share.getAttributes().put(ShareAttributes.KEY_OWNER, owner.getId());
        share.getAttributes().put(ShareAttributes.KEY_MODE, mode);
        share.getAttributes().put(ShareAttributes.KEY_SCOPE, scope);
        share.getAttributes().put(ShareAttributes.KEY_CREATED_AT, ShareAttributes.formatDate(now));
        setHistoryFrom(share, historyFrom);
        if (!link) {
            share.setPassword(body.getPassword());
        }

        share.setId(storage.addObject(share, new Request(new Columns.Exclude("id"))));
        if (!link) {
            storage.updateObject(share, new Request(
                    new Columns.Include("hashedPassword", "salt"), new Condition.Equals("id", share.getId())));
        } else {
            issueToken(share);
            storage.updateObject(share, new Request(
                    new Columns.Include("attributes"), new Condition.Equals("id", share.getId())));
        }
        actionLogger.create(request, getUserId(), share);

        if (scope.equals(ShareAttributes.SCOPE_FLEET)) {
            shareService.reconcile(share);
        } else {
            shareService.setPermissions(share.getId(), Device.class, deviceIds);
        }

        return Response.ok(toInfo(share, false)).build();
    }

    @Path("{id}")
    @PUT
    public ShareInfo update(
            @PathParam("id") long id, ShareRequest body, @QueryParam("userId") long userId) throws Exception {
        if (body == null) {
            throw badRequest("Body is required");
        }
        User owner = resolveOwner(userId);
        checkCanShare(owner);
        User share = findOwnShare(owner, id);
        boolean link = ShareAttributes.isLink(share);
        String currentMode = link ? ShareAttributes.MODE_LINK : ShareAttributes.MODE_LOGIN;
        if (body.getMode() != null && !body.getMode().equals(currentMode)) {
            throw badRequest("Mode cannot be changed");
        }

        if (body.getName() != null) {
            share.setName(normalizeName(body.getName()));
        }

        String scope = body.getScope() != null ? body.getScope() : share.getString(ShareAttributes.KEY_SCOPE);
        if (!ShareAttributes.SCOPE_DEVICES.equals(scope) && !ShareAttributes.SCOPE_FLEET.equals(scope)) {
            throw badRequest("Invalid scope");
        }
        Set<Long> deviceIds = null;
        if (scope.equals(ShareAttributes.SCOPE_DEVICES)
                && (body.getDeviceIds() != null || !scope.equals(share.getString(ShareAttributes.KEY_SCOPE)))) {
            deviceIds = checkDevices(owner, body.getDeviceIds());
        }

        boolean wasExpired = RdmShareService.isExpired(share, System.currentTimeMillis());
        if (body.hasExpiration()) {
            share.setExpirationTime(DateUtil.min(body.getExpiration(), owner.getExpirationTime()));
        }
        if (wasExpired && !RdmShareService.isExpired(share, System.currentTimeMillis())) {
            checkLimit(owner, share.getId()); // reativar conta no limite
        }

        if (body.getHistoryFrom() != null) {
            Date createdAt = ShareAttributes.getDate(share, ShareAttributes.KEY_CREATED_AT);
            setHistoryFrom(share, parseHistoryFrom(body.getHistoryFrom(), createdAt != null ? createdAt : new Date()));
        }

        if (body.getAllowCommands() != null) {
            boolean allowCommands = !link && body.getAllowCommands();
            if (allowCommands && !ownerCanCommand(owner)) {
                throw forbidden("Commands not allowed for this user");
            }
            share.setLimitCommands(!allowCommands);
        }
        if (link) {
            share.setLimitCommands(true); // link nunca manda comando, nem se o banco disser outra coisa
        }
        if (body.getAllowReports() != null) {
            share.setDisableReports(!(body.getAllowReports() && ownerCanReport(owner)));
        }

        var columns = new ArrayList<>(List.of(
                "name", "expirationTime", "limitCommands", "disableReports", "attributes"));
        if (!link) {
            if (body.getEmail() != null) {
                share.setEmail(checkEmail(body.getEmail(), share.getId()));
                columns.add("email");
            }
            if (body.getPassword() != null) {
                checkPassword(body.getPassword());
                share.setPassword(body.getPassword());
            }
        }
        share.getAttributes().put(ShareAttributes.KEY_SCOPE, scope);

        storage.updateObject(share, new Request(
                new Columns.Include(columns.toArray(new String[0])), new Condition.Equals("id", share.getId())));
        if (!link && body.getPassword() != null) {
            storage.updateObject(share, new Request(
                    new Columns.Include("hashedPassword", "salt"), new Condition.Equals("id", share.getId())));
        }

        if (scope.equals(ShareAttributes.SCOPE_FLEET)) {
            shareService.reconcile(share);
        } else {
            if (deviceIds != null) {
                shareService.setPermissions(share.getId(), Device.class, deviceIds);
            }
            shareService.reconcile(share);
        }

        // sessão e WebSocket abertos veem a mudança (validade, permissões) sem entrar de novo
        cacheManager.invalidateObject(true, User.class, share.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), share);
        return toInfo(share, false);
    }

    /** Link novo: revoga o token atual (sessões e WebSockets abertos com ele caem) e emite outro. */
    @Path("{id}/token")
    @POST
    public ShareInfo regenerateToken(@PathParam("id") long id, @QueryParam("userId") long userId) throws Exception {
        User owner = resolveOwner(userId);
        checkCanShare(owner);
        User share = findOwnShare(owner, id);
        if (!ShareAttributes.isLink(share)) {
            throw badRequest("Only link shares have a token");
        }
        revokeToken(share);
        issueToken(share);
        storage.updateObject(share, new Request(
                new Columns.Include("attributes"), new Condition.Equals("id", share.getId())));
        cacheManager.invalidateObject(true, User.class, share.getId(), ObjectOperation.UPDATE);
        actionLogger.edit(request, getUserId(), share);
        return toInfo(share, false);
    }

    private void revokeToken(User share) throws Exception {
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

    /** Revoga: apaga o usuário (permissões caem junto), derruba sessões e WebSockets. */
    @Path("{id}")
    @DELETE
    public Response remove(@PathParam("id") long id, @QueryParam("userId") long userId) throws Exception {
        User owner = resolveOwner(userId);
        User share = storage.getObject(User.class, new Request(
                new Columns.All(), new Condition.Equals("id", id)));
        boolean own = share != null && (ShareAttributes.getOwnerId(share) == owner.getId()
                || shareService.findLegacyShares(owner).stream().anyMatch(legacy -> legacy.getId() == id));
        if (!own) {
            throw notFound();
        }
        if (ShareAttributes.isLink(share)) {
            revokeToken(share);
        }
        storage.removeObject(User.class, new Request(new Condition.Equals("id", id)));
        cacheManager.invalidateObject(true, User.class, id, ObjectOperation.DELETE);
        accessBlockService.userUpdated(id);
        shareService.forget(id);
        actionLogger.remove(request, getUserId(), User.class, id);
        return Response.noContent().build();
    }

}
