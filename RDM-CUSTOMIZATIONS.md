# Customizações da RDM neste fork

Manifesto de tudo o que o fork `Mateuus/traccar` (branch `rdm-mod` = `master`) tem a mais que o
`traccar/traccar`. Serve a duas coisas:

1. **Pessoas e agentes**: saber, antes de mexer ou sincronizar, onde a RDM encosta no código do
   upstream, o que não pode deixar de valer e como provar que continua valendo.
2. **O verificador de sync** (`scripts/rdm-sync-check.sh`): o bloco `rdm-sync` no fim deste
   arquivo é lido pela máquina — âncoras que precisam existir depois do merge, APIs do upstream
   que vigiamos e arquivos que são nossos.

Levantado em 2026-12-08 a partir de `git diff upstream/master...rdm-mod` (HEAD `b80090c86`, upstream
`87e0be5e1`, v6.18.1+) **mais o WIP não commitado** (bloqueio de acesso e compartilhamentos F1),
commitados depois em `3c70061a4`; última revisão 2026-12-09 (cascata do `DELETE /api/users/{id}` nos
compartilhamentos).

## Regras

- **Customização nova = entrada nova aqui no mesmo commit** (seção humana + linhas no bloco
  `rdm-sync`). O verificador acusa "manifesto desatualizado" para todo arquivo que difere do
  upstream e não está coberto por `OWN` ou `ANCHOR`.
- Edição em arquivo do upstream: pequena, no fim das listas, com comentário `RDM:`; lógica em
  arquivo novo; dado novo em `attributes` (`rdm.*`) quando der.
- Sync: rodar `scripts/rdm-sync-check.sh` **antes** do merge (prever) e **depois** (`--since
  backup-pre-sync-<hash>`), e só declarar o sync pronto com o relatório verde ou com cada atenção
  explicada. Roteiro completo no agent `rdm-traccar-servidor`.

## Resumo

| id | Customização | Estado | Arquivos nossos | Ganchos em arquivos do upstream |
|---|---|---|---|---|
| `ancora` | Âncora (saída de geocerca `isAnchor` → `engineStop` + evento) | commitado | 3 | 3 (ProcessingHandler, Event, Keys) |
| `webpush` | Notificator Web Push VAPID | commitado | 10 | 3 (NotificatorManager, Keys, changelog-master) |
| `notif-padrao` | Notificações padrão `rdm.autoAssign` / `rdm.managed` / `rdm.disabled` | commitado | 2 | 3 (UserResource, NotificationResource, NotificationManager) |
| `share` | Share múltiplo (vários links, listagem, revogação, flag de comando) | commitado | 1 (arquivo do upstream reescrito) | ShareResource inteiro |
| `avatar` | Foto de perfil `/api/users/{id}/image` | commitado | 1 | 3 (UserResource, MediaFilter, MediaManager) |
| `metrics` | `/api/metrics` (CPU, memória, disco, conexões) | commitado | 1 | 0 |
| `bigint` | `BIGINT` em `tc_positions.id`, `tc_events.id/positionid`, `tc_actions.id` | commitado | 1 | 1 (changelog-master) |
| `points` | `tc_points`/`tc_user_point` em banco que já rodou o 6.18.0 | commitado | 1 | 1 (changelog-master) |
| `docker` | Imagem `docker/Dockerfile.rdm` (fork + traccar-web + JRE jlink) | commitado | 1 | 0 (depende do layout do upstream) |
| `access-block` | Bloqueio de acesso `rdm.access.*` (inadimplência/contrato) | commitado | 12 | 4 (AsyncSocketServlet, NotificationManager, MediaFilter, UserResource) |
| `rdm-shares` | Compartilhamentos `/api/rdm/shares` (F1) | commitado | 9 | 3 (UserResource.get, UserResource.remove, MediaFilter) |
| `session-origin` | Origem do navegador na sessão criada por GET (token / "entrar como") atrás de proxy | commitado | 2 | 0 |
| `session-user` | Entrada por token que não autentica (usuário apagado, revogado, truncado) → 401 limpo; "entrar como" de id inexistente → 404 | commitado | 2 | 0 |
| `repo` | `.gitignore`, lixo histórico versionado, este manifesto e o verificador | commitado | 4 | 1 (.gitignore) |

Total: **14 entradas** (12 features + docker + repo), **10 arquivos do upstream com ganchos**
(ProcessingHandler, Event, Keys, NotificatorManager, NotificationManager, NotificationResource,
UserResource, MediaFilter, MediaManager, AsyncSocketServlet) + `ShareResource` reescrito +
`changelog-master.xml` + `.gitignore`. São **13 arquivos do upstream modificados** e **49 arquivos só
nossos**. Âncoras: 51; APIs do upstream vigiadas: 38.

---

## `ancora` — Âncora

- **Commits**: `4ed3e6ae4`, `1cb90921b` (não perder o evento quando o bloqueio falha), `70a78bd27`
  (porta para `BasePositionEventHandler`). Doc: `ANCHOR-EXIT-SYSTEM.md`.
- **Arquivos nossos**: `src/main/java/org/traccar/handler/events/AnchorExitEventHandler.java`,
  `ANCHOR-EXIT-SYSTEM.md`, `anchor-exit-config-example.xml`.
- **Ganchos no upstream**:
  - `ProcessingHandler.java` — import + `AnchorExitEventHandler.class,` na lista de event handlers,
    **logo depois de `GeofenceEventHandler.class`**.
  - `model/Event.java` — `TYPE_ANCHOR_EXIT_BLOCK = "anchorExitBlock"` (depois das constantes de geofence).
  - `config/Keys.java` — `EVENT_ANCHOR_EXIT_ENABLED` (`event.anchorExit.enabled`, CONFIG, false) e
    `EVENT_ANCHOR_EXIT_DESTROY_GEOFENCE` (`event.anchorExit.destroyGeofence`, CONFIG, true).
- **Invariantes**: estende `BasePositionEventHandler` (recebe `lastPosition`, descarta posição fora de
  ordem); roda depois do `GeofenceEventHandler`; evento `anchorExitBlock` gravado **sempre**, com
  `blocked` true/false; a geocerca só é destruída se `blocked=true` (`engineStop` usa `noQueue` e falha
  com o aparelho offline).
- **Testes**: nenhum automatizado (o caminho `blocked=true` nunca foi exercitado com aparelho real).
- **Conferir no sync**: assinatura de `BasePositionEventHandler.onPosition`, `CommandsManager.sendCommand`,
  mudanças na lista de event handlers (o upstream já inseriu `BusinessHandler` perto dela).
- **Pendência conhecida**: não existe `templates/notifications/*/anchorExitBlock.vm` — uma notificação
  desse tipo não tem texto até criar os templates.

## `webpush` — Notificator Web Push (VAPID)

- **Commits**: `f75879e25`, `285c52aa6`, `528e36686`, `10bf993a5`, `c0bd80279`, `d422f73eb`,
  `78defc26b`, `61c562f24`. Doc: `WEB-PUSH-VAPID.md`.
- **Arquivos nossos**: `notificators/NotificatorWebPush.java`, `notificators/webpush/{VapidSigner,WebPushEncryption,WebPushKeys}.java`,
  `api/resource/PushSubscriptionResource.java` (`/api/push/{publicKey,subscribe,unsubscribe,subscriptions}`),
  `model/PushSubscription.java`, `schema/changelog-rdm-webpush.xml` (`tc_push_subscriptions`), testes
  `VapidSignerTest`, `WebPushEncryptionTest` (vetores do RFC 8291/8292).
- **Ganchos no upstream**:
  - `notification/NotificatorManager.java` — `"webpush", NotificatorWebPush.class` no `Map.of`
    (**10º par: o 11º notificator do upstream quebra a compilação → trocar por `Map.ofEntries`**).
  - `config/Keys.java` — `notificator.webpush.{publicKey,privateKey,subject,ttl}` (CONFIG).
  - `schema/changelog-master.xml` — include `changelog-rdm-webpush.xml` no bloco RDM (último).
- **Invariantes**: sem biblioteca nova (cripto própria); `Content-Encoding: aes128gcm` vai na
  `Variant` da entidade (o Jersey apaga o `.header(...)` em silêncio); DTO do subscribe com
  `@JsonIgnoreProperties(ignoreUnknown = true)` (o `ObjectMapper` do Traccar não ignora campo desconhecido).
- **Conferir no sync**: API de `Notificator`/`NotificationFormatter`, quantidade de notificators no
  `Map.of`, mudanças em `WebHelper`/cliente HTTP.

## `notif-padrao` — Notificações padrão

- **Commit**: `a9c8ac2c3`. Doc: `NOTIFICACOES-PADRAO.md`.
- **Arquivos nossos**: `helper/model/NotificationUtil.java`.
- **Ganchos no upstream**:
  - `api/resource/UserResource.java` — `copyDefaultNotifications(entity.getId())` no fim do `add`
    (+ método privado). Copia as regras `rdm.autoAssign` do criador/admin, marcadas `rdm.managed`.
  - `api/resource/NotificationResource.java` — overrides de `update` (`NotificationUtil.checkEditable`)
    e `remove` (`NotificationUtil.checkRemovable`).
  - `database/NotificationManager.java` — filtro `!notification.getBoolean(NotificationUtil.ATTRIBUTE_DISABLED)`.
- **Invariantes**: falha na cópia nunca derruba o cadastro; regra `rdm.managed` só liga/desliga
  (`rdm.disabled`) para não-admin; a trava é no servidor, não na tela.
- **Testes**: nenhum automatizado.
- **Divergência a avaliar**: `copyDefaultNotifications` usa `cacheManager.invalidatePermission(...)`;
  o upstream (`BaseObjectResource`, `PermissionsResource`) passou a usar
  `broadcastService.invalidatePermission(...)`, que propaga entre nós do cluster. Em nó único é
  equivalente; com mais de um nó, trocar.

## `share` — Share múltiplo (`ShareResource` da RDM)

- **Commits**: `383c2abd5`, `5dd3fe15a`; merges de 16/11 e 08/12 (conflito semântico resolvido nos dois).
- **Arquivo**: `api/resource/ShareResource.java` — arquivo do upstream **reescrito** (todo sync em que
  o upstream mexe nele dá conflito).
- **Contrato que o `traccar-nextjs` usa** (não mudar sem combinar):
  - `POST /api/share/device` (form: `deviceId`, `expiration`, `allowCommands`=true, `allowReports`=true,
    `name`) → **texto puro com o token** (o upstream devolve JSON `ShareLink{token,expiration}`).
    Segundo POST do mesmo (dono, veículo, nome) atualiza, não dá 409.
  - `GET /api/share/device?deviceId=` → **lista** de `ShareInfo` (o upstream devolve 1 link).
  - `DELETE /api/share/{id}`; `DELETE /api/share/device/{id}` e `/share/group/{id}` revogam o link sem nome.
  - `POST /api/share/group` (como o upstream).
- **Invariantes**: chave do usuário de share `user:<idDono>:device:<idObjeto>[:nome]`; chave antiga
  `<e-mail>:<uniqueId>` listável/revogável e migrada no próximo POST; `invalidateObject` ao revogar e ao
  atualizar; expiração nula limitada à do dono; 403 sem permissão. Token sem expiração vale 7 dias
  (`TokenManager.DEFAULT_EXPIRATION_DAYS`).
- **Testes**: nenhum automatizado do `ShareResource` (o `findShareOwner` do WIP tem 2 testes de chave).
- **Conferir no sync**: qualquer commit do upstream em `ShareResource`, `TokenManager`/`TokenPurpose`,
  `PermissionsService.checkUserUpdate` (regra do `:` no e-mail, `temporary`), `User.setEmail`.
  **traccar-web do submódulo**: o `SharePage` oficial novo lê JSON do POST e `GET /share/device` como
  objeto único — incompatível com o nosso contrato na imagem `Dockerfile.rdm` (o painel do cliente é o
  traccar-nextjs; o traccar-web é só apoio administrativo).

## `avatar` — Foto de perfil

- **Commit**: `13f7d263e`.
- **Arquivos nossos**: `helper/model/UserAvatar.java` (pasta `avatars/`, atributos `rdm.avatar`, `rdm.avatarTime`).
- **Ganchos no upstream**:
  - `api/resource/UserResource.java` — `POST/DELETE /users/{id}/image` (+ GET) e, no `remove`, apagar o
    arquivo (`mediaManager.deleteFile(UserAvatar.DIRECTORY, ...)`).
  - `api/MediaFilter.java` — ramo `UserAvatar.DIRECTORY.equals(parts[1])` com `permissionsService.checkUser(userId, ownerId)`.
  - `database/MediaManager.java` — método novo `deleteFile(String uniqueId, String name)`.
- **Invariantes**: dono/admin/gerente 200, outro usuário 403, sem login 401 (testado por curl em 16/11);
  foto sai do disco junto com a conta.
- **Testes**: nenhum automatizado.
- **Conferir no sync**: `MediaFilter.doFilter` (o upstream reescreveu em 6.17 com
  `loginService.login(request)` e CSP `sandbox`), API de `MediaManager`.

## `metrics` — `/api/metrics`

- **Commit**: `157a09569`. **Arquivo**: `api/resource/MetricsResource.java` (só admin).
- **Depende de**: `StatisticsManager.messageStoredCount()`, `Log.getStorageSpace()`.
- **Testes**: nenhum automatizado.

## `bigint` — chaves 64 bits

- **Commits**: `e9bdc2734`, `9a855b038`. **Arquivo**: `schema/changelog-rdm-bigint-positions.xml`
  (changeSets `rdm-bigint-tc-positions-id`, `rdm-bigint-tc-events-positionid`, `rdm-bigint-tc-events-id`,
  `rdm-bigint-tc-actions-id`).
- **Invariantes**: SQL cru `MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT` (nunca `<modifyDataType>`
  em autoincrement no MySQL); include no bloco RDM, depois de todos os do upstream. Desde 08/12 o
  `changelog-4.0-clean` do upstream já nasce BIGINT em banco novo → os nossos viram MARK_RAN.
- **Conferir no sync**: changelog novo do upstream que mexa nessas colunas.

## `points` — `tc_points` em banco antigo

- **Commit**: `b80090c86`. **Arquivo**: `schema/changelog-rdm-points.xml` (`rdm-points-tables`,
  precondition: tabela não existe).
- **Por quê**: o upstream enfiou `tc_points`/`tc_user_point` **dentro** do changeSet `changelog-6.18.0`,
  que dev e prod já tinham aplicado. É o caso típico de **changeSet publicado editado in place** — o
  verificador compara cada changeSet por id e acusa como quebra.
- **Conferir no sync**: se o upstream mudar a definição de `tc_points` no 6.18.0 de novo, espelhar aqui.

## `docker` — imagem da RDM

- **Commit**: `12c71c117`. **Arquivo**: `docker/Dockerfile.rdm`.
- **Depende de**: layout do upstream (`setup/traccar.xml`, `schema/`, `templates/`, `traccar-web` com
  `npm run build`), lista de módulos do `jlink` dos `docker/Dockerfile.*` oficiais.
- **Divergência conhecida (08/12)**: o upstream adicionou `jdk.net` ao `jlink` (`53e3bb908`, "Add missing
  java module") e usa Temurin 25; o `Dockerfile.rdm` ainda tem `java.se,jdk.charsets,jdk.crypto.ec,jdk.unsupported`
  em Temurin 21. O verificador compara as listas a cada execução.

## `access-block` — Bloqueio de acesso `rdm.access.*`

- **Plano**: `Docs/Plano-Bloqueio-Acesso.md` §4.2 (fora do repo).
- **Arquivos nossos**: `api/security/AccessBlockService.java` (decisão + cache 5 min + cascata
  gestor/link → `parent`), `api/security/AccessAttributes.java` (`rdm.access.*`/`tarkan.msg.*` só admin
  grava), `api/resource/AccessBlockFilter.java` (`@Provider`, `Priorities.USER + 100`, `abortWith` 403
  JSON), `api/AccessBlockSocket.java` (estende `AsyncSocket`, fecha com 4403 `ACCESS_BLOCKED`),
  `api/RdmServletError.java` (erro JSON dos ganchos do `MediaFilter`: status + `application/json` +
  corpo, sem `sendError`; mesmo corpo do `AccessBlockFilter.blockedBody` e do
  `RdmShareGuardFilter.errorBody`).
- **Ganchos no upstream**:
  - `api/AsyncSocketServlet.java` — campo `@Inject AccessBlockService` + `new AccessBlockSocket(...)` no lugar de `new AsyncSocket(...)`.
  - `database/NotificationManager.java` — campo `@Inject` + `accessBlockService.checkSafe(user) != null` na condição de bloqueio.
  - `api/MediaFilter.java` — campo `@Inject` + 403 para mídia de dispositivo de quem está bloqueado (avatar
    continua), respondido por `RdmServletError.accessBlocked(httpResponse, blocked)`:
    `{"error":"ACCESS_BLOCKED","reason":...,"inherited":...}` em JSON, igual ao `AccessBlockFilter`.
  - `api/resource/UserResource.java` — `AccessAttributes.preserve(null, entity)` no `add`, override de
    `update` (`preserve(before, entity)` + `userUpdated`), `userUpdated(id)` no `remove`.
- **Invariantes**: filtros em `org.traccar.api.resource` (o `ApiResourceConfig` registra por varredura do
  pacote); roda depois do `SecurityRequestFilter` (`Priorities.AUTHENTICATION`); "entrar como" grava
  `rdm.impersonatorId` na sessão nova (o `SessionHelper.userLogin` invalida a antiga);
  **`AccessBlockSocket` precisa sobrescrever todo `onUpdate*` de `ConnectionManager.UpdateListener`** —
  tipo de push novo do upstream vaza para cliente bloqueado sem erro de compilação.
- **Testes**: `AccessBlockServiceTest`, `AccessAttributesTest`, `AccessBlockFilterTest`,
  `AccessBlockSocketTest`, `NotificationManagerAccessBlockTest`, `UserResourceAccessTest`,
  `MediaFilterRdmTest` (403/404 dos ganchos do `MediaFilter` em JSON sem `sendError`; 401/403 do upstream
  continuam por `sendError`).
- **Conferir no sync**: construtor de `AsyncSocket` e `UserPrincipal`, interface `UpdateListener`,
  `SessionHelper`, `LoginService.login(...)`, `@Priority` do `SecurityRequestFilter`, `packages(...)` do `ApiResourceConfig`.

## `rdm-shares` — Compartilhamentos `/api/rdm/shares` (F1)

- **Plano**: `Docs/Plano-Compartilhamentos.md` §4 (fora do repo).
- **Arquivos nossos**: `api/resource/RdmShareResource.java`, `api/security/RdmShareService.java`,
  `api/security/ShareAttributes.java` (`rdm.share.*`), `api/resource/RdmShareGuardFilter.java`
  (`Priorities.USER + 200`), `api/resource/RdmShareHistoryFilter.java` (`@PreMatching`, corta `from`/`to`
  de `positions`, `reports`, `statistics`).
- **Ganchos no upstream**: `api/resource/UserResource.java` — parâmetro `includeShares` no `get` +
  `RdmShareService.hideShares(...)` + filtro em Java antes do retorno; no `remove`, campo `@Inject
  RdmShareService` + 1 linha `shareService.removeOwnerShares(request, getUserId(), id, user)` depois do
  `super.remove` (apagar o dono apaga os derivados `rdm.share.ownerId` e os links antigos do
  `ShareResource`, com token revogado, cache invalidado e WebSocket derrubado — o mesmo
  `RdmShareService.removeShare` do `DELETE /api/rdm/shares/{id}`; com o dono já inexistente, o DELETE do
  administrador limpa os órfãos pelo atributo). `api/MediaFilter.java` — depois do
  `checkPermission` do dispositivo, `RdmShareHistoryFilter.isMediaVisible(loginResult.getUser(), path)`
  (se falso, `RdmServletError.notFound(httpResponse)` → 404 `{"error":"NOT_FOUND"}` em JSON). O
  `ShareResource` não é tocado.
- **Corte de histórico na mídia** (`/api/media/{uniqueId}/{arquivo}`, regra em
  `RdmShareHistoryFilter.isMediaVisible`): sem `rdm.share.historyFrom`, nada muda; `device.*`/`icon.*`
  (foto e ícone do veículo, `DeviceResource.uploadImage`) passam sempre; `yyyyMMddHHmmss.*` — o nome que o
  `MediaManager.writeFile` dá a toda mídia vinda de aparelho, hora de gravação no servidor no fuso da JVM
  — passa só do segundo do corte em diante; qualquer outro nome dá 404 (sem data não se prova que é
  posterior). A data é a de chegada ao servidor: foto da fila do aparelho tirada antes do corte e
  descarregada depois passa. Não se busca a posição/evento que cita o arquivo (nome só no JSON de
  `attributes`, sem índice). Mudar o fuso da JVM entre gravar e ler desloca o corte nessa diferença.
- **Invariantes**: usuário de compartilhamento sempre `readonly`, `deviceReadonly`, `userLimit=0`,
  `deviceLimit=0`; links antigos do `ShareResource` aparecem como `legacy: true`; compartilhamento não
  sobrevive ao dono (o `remove` do `UserResource` precisa continuar chamando `removeOwnerShares`); o
  `RdmShareHistoryFilter` identifica o usuário com o mesmo `LoginService` do `SecurityRequestFilter`
  (mudança no esquema de autenticação do upstream precisa ser espelhada); "toda a frota" depende de
  `Condition.Permission` não considerar gestor (`tc_user_user`).
- **Testes**: `RdmShareResourceTest`, `RdmShareFiltersTest`, `UserResourceShareTest`, `RdmShareMediaTest`
  (`testMatchesMediaManagerNaming` grava com o `MediaManager` de verdade e lê o nome: quebra se o
  upstream mudar o formato).
- **Conferir no sync**: `@Path` de `PositionResource`/`ReportResource`/`StatisticsResource`, classes de
  `Condition`, assinatura de `UserResource.get` e `UserResource.remove`, `LoginService.login(...)`,
  nome de arquivo do `MediaManager.writeFile` e o ramo de dispositivo do `MediaFilter.doFilter`.

## `session-origin` — Origem do navegador na sessão criada por GET (atrás do proxy do Next)

- **Problema** (achado na F2 dos compartilhamentos, 08/12): o upstream (`SessionHelper.userLogin`)
  grava o `Origin` do login na sessão e `SessionHelper.isSessionOriginValid` exige, em toda requisição
  que traz `Origin`, o mesmo valor — ou, se a sessão não gravou origem, que o host do `Origin` seja o do
  `Host`. Entrada por token (`GET /api/session?token=`) e "entrar como" (`GET /api/session/{id}`) são GET
  da mesma origem, sem `Origin`: a sessão nasce sem origem e, atrás do rewrite do Next (que troca o
  `Host` pelo do Traccar), todo POST seguinte leva 401 — o primeiro é o `POST /api/session/token` do
  WebSocket. Login por senha (POST, com `Origin`) não é afetado.
- **Arquivos nossos**: `api/resource/RdmSessionOriginFilter.java` (`@Provider`, `Priorities.USER + 300`).
  Na resposta 200 dessas duas rotas, se a sessão ficou sem origem: "entrar como" herda a da sessão
  anterior; senão usa a origem (esquema://host[:porta]) do `Referer`. Sem `Referer`, vale a regra do upstream.
- **Ganchos no upstream**: nenhum.
- **Invariantes**: não usa `X-Forwarded-Host` (o upstream não confia nele em lugar nenhum); OpenID fica
  de fora (o `Referer` da volta é o do provedor); nunca sobrescreve origem já gravada; só age em 200.
- **Testes**: `RdmSessionOriginFilterTest` (inclui `testUpstreamRejectsTokenSessionBehindProxy`, que
  documenta o comportamento do upstream — se ele passar a falhar, o upstream mudou a regra e o filtro
  pode ter ficado redundante ou errado).
- **Conferir no sync**: `SessionHelper` (`ORIGIN_KEY`, `userLogin`, `isSessionOriginValid`), rotas GET do
  `SessionResource` (`?token=` e `{id}`).

## `session-user` — Entrada por token que não autentica / "entrar como" de id inexistente

- **Problema** (achado no deploy dos compartilhamentos, 09/12): `LoginService.login(token)` devolve
  `LoginResult` com usuário `null` quando o token é íntegro mas o usuário foi apagado (link apagado por
  `DELETE /api/share/{id}`, dono apagado em cascata), e o `SessionResource.get(token)` passa o `null` ao
  `SessionHelper.userLogin` → NPE → `ResourceErrorHandler` responde 400 com stack trace
  (`web.showStackTraces` é `true` por padrão). Os demais tokens que não autenticam (revogado, expirado,
  usuário desabilitado) davam 401 também com stack trace, e token truncado dava 400
  (`NegativeArraySizeException` no `CryptoManager.verify`). Mesmo NPE no `GET /api/session/{id}` de
  administrador para id inexistente (o `checkUser` libera admin sem olhar a linha).
- **Arquivos nossos**: `api/resource/RdmSessionUserFilter.java` (`@Provider`, `Priorities.USER`). Em
  `GET /api/session?token=`, chama o mesmo `LoginService.login(token)` antes do recurso: sem usuário ou
  com exceção de credencial/formato → `abortWith(401)` com `{"error":"UNAUTHORIZED"}` (o `abortWith` não
  passa pelo `ResourceErrorHandler`, então sem stack trace); token bom ou `StorageException` → segue para
  o recurso. Em `GET /api/session/{id}`: alvo inexistente e quem pede é administrador → 404
  `{"error":"NOT_FOUND"}`; não administrador segue para o `checkUser` (404 revelaria quais ids existem).
- **Corpo obrigatório nos erros dos filtros RDM** (09/12): resposta de erro sem entidade faz o Jersey
  chamar `sendError`, e o Jetty devolve a página HTML de erro padrão, que **repete a URI com o
  `?token=` do link**. Todo erro gerado por filtro nosso usa `RdmShareGuardFilter.errorResponse`
  (`{"error":"<código>"}`, JSON): 401/404 aqui, 503 do `RdmShareHistoryFilter`, 404 de evento anterior ao
  corte no `RdmShareGuardFilter`; 403 `SHARE_FORBIDDEN` e `ACCESS_BLOCKED` mantêm o JSON de sempre. Não se
  usou `ServerProperties.RESPONSE_SET_STATUS_OVER_SEND_ERROR` porque mudaria as respostas do upstream.
  Os ganchos nossos no `MediaFilter` (filtro de servlet, fora do Jersey) seguem a mesma regra por
  `RdmServletError` (09/12): 403 `ACCESS_BLOCKED` e 404 do corte de histórico em JSON, sem `sendError`.
  Os `sendError` do próprio upstream no `MediaFilter` (401 sem login, 403 de dispositivo alheio) ficam
  como estão, com a página do Jetty (mídia só aceita cookie, sem token na URL).
- **Ganchos no upstream**: nenhum. O comportamento geral do `ResourceErrorHandler` não muda.
- **Outros caminhos de token, conferidos (sem NPE, não mexidos)**: `Authorization: Bearer`
  (`SecurityRequestFilter` checa `getUser() != null` → 401, com stack trace no corpo pelo mapper);
  WebSocket `?token=` (`AsyncSocketServlet` devolve `null` no creator → sem upgrade, HTTP 200 vazio, igual
  ao token revogado; token truncado no WS dá 500); MCP (`McpAuthFilter` checa); mídia e sessão por cookie
  de usuário apagado → 401.
- **Testes**: `RdmSessionUserFilterTest` (inclui `testUpstreamOrphanTokenHasNoUser`, que documenta o
  contrato do upstream do qual o filtro depende, e `testBearerOrphanTokenIsUnauthorized`).
- **Conferir no sync**: `SessionResource.get(...)`, `LoginService.login(String token)`,
  `SessionHelper.userLogin`. Se o upstream corrigir o NPE, o filtro vira redundante (não conflita).

## `repo` — arquivos auxiliares

- `.gitignore` (+ `local-test.xml`, `logs/`), `traccar.xml` da raiz (exemplo da Âncora, H2 em memória —
  **não** é a config real) e `logs/traccar.log` (lixo histórico do commit da Âncora), este manifesto e
  `scripts/rdm-sync-check.sh`.

---

## Bloco para o verificador

Formato: uma regra por linha, campos separados por ` :: `. Caminhos relativos à raiz do repo; regex
é Python (`re.search`) aplicada **linha a linha**, ou ao arquivo inteiro se começar com `(?s)`.

- `CUSTOM :: id :: commitado|wip :: nome` — customização. Regras de uma `wip` são puladas quando o
  verificador roda sem o WIP.
- `OWN :: id :: glob` — arquivo nosso (ou do upstream reescrito por nós).
- `ANCHOR :: id :: arquivo :: regex :: descrição` — precisa casar **no resultado do merge**; não casou = quebra.
- `WATCH :: id :: arquivo :: regex :: por quê` — API do upstream de que dependemos; o verificador
  extrai as linhas (assinatura até `{`/`;`) antes e depois e acusa diferença como atenção.
- `ACCEPT :: id-da-checagem :: motivo` — rebaixa uma atenção conhecida para "aceito" (use com parcimônia,
  com data no motivo). Quebra só pode ser aceita para `schema-inplace:<changeSet>@<hash>` — changeSet do
  upstream editado in place **depois** de compensado por um `changelog-rdm-*.xml`; o hash prende o aceite
  ao conteúdo, então uma nova edição do mesmo changeSet volta a acusar.

```rdm-sync
CUSTOM :: ancora :: commitado :: Âncora (anchorExitBlock)
CUSTOM :: webpush :: commitado :: Notificator Web Push VAPID
CUSTOM :: notif-padrao :: commitado :: Notificações padrão rdm.autoAssign/rdm.managed
CUSTOM :: share :: commitado :: Share múltiplo (ShareResource RDM)
CUSTOM :: avatar :: commitado :: Foto de perfil
CUSTOM :: metrics :: commitado :: /api/metrics
CUSTOM :: bigint :: commitado :: BIGINT em positions/events/actions
CUSTOM :: points :: commitado :: changelog-rdm-points
CUSTOM :: docker :: commitado :: Dockerfile.rdm
CUSTOM :: access-block :: commitado :: Bloqueio de acesso rdm.access.*
CUSTOM :: rdm-shares :: commitado :: Compartilhamentos /api/rdm/shares (F1)
CUSTOM :: session-origin :: commitado :: Origem do navegador na sessão criada por GET (proxy)
CUSTOM :: session-user :: commitado :: Token que não autentica → 401 limpo; entrar como inexistente → 404
CUSTOM :: repo :: commitado :: Arquivos auxiliares do repo

OWN :: ancora :: src/main/java/org/traccar/handler/events/AnchorExitEventHandler.java
OWN :: ancora :: ANCHOR-EXIT-SYSTEM.md
OWN :: ancora :: anchor-exit-config-example.xml
OWN :: webpush :: src/main/java/org/traccar/notificators/NotificatorWebPush.java
OWN :: webpush :: src/main/java/org/traccar/notificators/webpush/*
OWN :: webpush :: src/test/java/org/traccar/notificators/webpush/*
OWN :: webpush :: src/main/java/org/traccar/api/resource/PushSubscriptionResource.java
OWN :: webpush :: src/main/java/org/traccar/model/PushSubscription.java
OWN :: webpush :: schema/changelog-rdm-webpush.xml
OWN :: webpush :: WEB-PUSH-VAPID.md
OWN :: notif-padrao :: src/main/java/org/traccar/helper/model/NotificationUtil.java
OWN :: notif-padrao :: NOTIFICACOES-PADRAO.md
OWN :: share :: src/main/java/org/traccar/api/resource/ShareResource.java
OWN :: avatar :: src/main/java/org/traccar/helper/model/UserAvatar.java
OWN :: metrics :: src/main/java/org/traccar/api/resource/MetricsResource.java
OWN :: bigint :: schema/changelog-rdm-bigint-positions.xml
OWN :: points :: schema/changelog-rdm-points.xml
OWN :: docker :: docker/Dockerfile.rdm
OWN :: access-block :: src/main/java/org/traccar/api/security/AccessBlockService.java
OWN :: access-block :: src/main/java/org/traccar/api/security/AccessAttributes.java
OWN :: access-block :: src/main/java/org/traccar/api/resource/AccessBlockFilter.java
OWN :: access-block :: src/main/java/org/traccar/api/AccessBlockSocket.java
OWN :: access-block :: src/test/java/org/traccar/api/security/AccessBlockServiceTest.java
OWN :: access-block :: src/test/java/org/traccar/api/security/AccessAttributesTest.java
OWN :: access-block :: src/test/java/org/traccar/api/resource/AccessBlockFilterTest.java
OWN :: access-block :: src/test/java/org/traccar/api/AccessBlockSocketTest.java
OWN :: access-block :: src/test/java/org/traccar/database/NotificationManagerAccessBlockTest.java
OWN :: access-block :: src/test/java/org/traccar/api/resource/UserResourceAccessTest.java
OWN :: access-block :: src/main/java/org/traccar/api/RdmServletError.java
OWN :: access-block :: src/test/java/org/traccar/api/MediaFilterRdmTest.java
OWN :: rdm-shares :: src/main/java/org/traccar/api/resource/RdmShareResource.java
OWN :: rdm-shares :: src/main/java/org/traccar/api/security/RdmShareService.java
OWN :: rdm-shares :: src/main/java/org/traccar/api/security/ShareAttributes.java
OWN :: rdm-shares :: src/main/java/org/traccar/api/resource/RdmShareGuardFilter.java
OWN :: rdm-shares :: src/main/java/org/traccar/api/resource/RdmShareHistoryFilter.java
OWN :: rdm-shares :: src/test/java/org/traccar/api/resource/RdmShareResourceTest.java
OWN :: rdm-shares :: src/test/java/org/traccar/api/resource/RdmShareFiltersTest.java
OWN :: rdm-shares :: src/test/java/org/traccar/api/resource/UserResourceShareTest.java
OWN :: rdm-shares :: src/test/java/org/traccar/api/resource/RdmShareMediaTest.java
OWN :: session-origin :: src/main/java/org/traccar/api/resource/RdmSessionOriginFilter.java
OWN :: session-origin :: src/test/java/org/traccar/api/resource/RdmSessionOriginFilterTest.java
OWN :: session-user :: src/main/java/org/traccar/api/resource/RdmSessionUserFilter.java
OWN :: session-user :: src/test/java/org/traccar/api/resource/RdmSessionUserFilterTest.java
OWN :: repo :: traccar.xml
OWN :: repo :: logs/traccar.log
OWN :: repo :: RDM-CUSTOMIZATIONS.md
OWN :: repo :: scripts/rdm-sync-check.sh

ANCHOR :: ancora :: src/main/java/org/traccar/ProcessingHandler.java :: ^import org\.traccar\.handler\.events\.AnchorExitEventHandler; :: import do handler
ANCHOR :: ancora :: src/main/java/org/traccar/ProcessingHandler.java :: (?s)GeofenceEventHandler\.class,\s*AnchorExitEventHandler\.class, :: handler logo depois do GeofenceEventHandler
ANCHOR :: ancora :: src/main/java/org/traccar/model/Event.java :: TYPE_ANCHOR_EXIT_BLOCK = "anchorExitBlock" :: constante do evento
ANCHOR :: ancora :: src/main/java/org/traccar/config/Keys.java :: "event\.anchorExit\.enabled" :: chave event.anchorExit.enabled
ANCHOR :: ancora :: src/main/java/org/traccar/config/Keys.java :: "event\.anchorExit\.destroyGeofence" :: chave event.anchorExit.destroyGeofence
ANCHOR :: ancora :: src/main/java/org/traccar/handler/events/AnchorExitEventHandler.java :: extends BasePositionEventHandler :: base que entrega lastPosition
ANCHOR :: webpush :: src/main/java/org/traccar/notification/NotificatorManager.java :: "webpush", NotificatorWebPush\.class :: canal webpush registrado
ANCHOR :: webpush :: src/main/java/org/traccar/config/Keys.java :: "notificator\.webpush\.publicKey" :: chave VAPID pública
ANCHOR :: webpush :: src/main/java/org/traccar/config/Keys.java :: "notificator\.webpush\.privateKey" :: chave VAPID privada
ANCHOR :: webpush :: src/main/java/org/traccar/config/Keys.java :: "notificator\.webpush\.subject" :: subject VAPID
ANCHOR :: webpush :: src/main/java/org/traccar/config/Keys.java :: "notificator\.webpush\.ttl" :: TTL do push
ANCHOR :: webpush :: schema/changelog-master.xml :: changelog-rdm-webpush\.xml :: include do schema de push
ANCHOR :: webpush :: src/main/java/org/traccar/api/resource/PushSubscriptionResource.java :: @JsonIgnoreProperties\(ignoreUnknown = true\) :: DTO tolera campo desconhecido
ANCHOR :: webpush :: src/main/java/org/traccar/notificators/NotificatorWebPush.java :: new Variant\(.*"aes128gcm"\) :: Content-Encoding pela Variant
ANCHOR :: notif-padrao :: src/main/java/org/traccar/database/NotificationManager.java :: NotificationUtil\.ATTRIBUTE_DISABLED :: regra desligada não dispara
ANCHOR :: notif-padrao :: src/main/java/org/traccar/api/resource/UserResource.java :: copyDefaultNotifications\(entity\.getId\(\)\) :: cópia no POST /users
ANCHOR :: notif-padrao :: src/main/java/org/traccar/api/resource/NotificationResource.java :: NotificationUtil\.checkEditable\( :: trava de edição
ANCHOR :: notif-padrao :: src/main/java/org/traccar/api/resource/NotificationResource.java :: NotificationUtil\.checkRemovable\( :: trava de exclusão
ANCHOR :: share :: src/main/java/org/traccar/api/resource/ShareResource.java :: public String shareDevice\( :: POST devolve token em texto
ANCHOR :: share :: src/main/java/org/traccar/api/resource/ShareResource.java :: public List<ShareInfo> getDeviceShares\( :: GET devolve lista
ANCHOR :: share :: src/main/java/org/traccar/api/resource/ShareResource.java :: public Response deleteShare\(@PathParam\("id"\) long id\) :: DELETE /share/{id}
ANCHOR :: share :: src/main/java/org/traccar/api/resource/ShareResource.java :: @FormParam\("allowCommands"\) :: flag de comando
ANCHOR :: share :: src/main/java/org/traccar/api/resource/ShareResource.java :: return "user:" \+ user\.getId\(\) \+ ":"; :: chave nova user:<id>:
ANCHOR :: avatar :: src/main/java/org/traccar/api/MediaFilter.java :: UserAvatar\.DIRECTORY\.equals\(parts\[1\]\) :: ramo de avatares
ANCHOR :: avatar :: src/main/java/org/traccar/api/MediaFilter.java :: permissionsService\.checkUser\(userId, ownerId\) :: autorização do avatar
ANCHOR :: avatar :: src/main/java/org/traccar/database/MediaManager.java :: public boolean deleteFile\(String uniqueId, String name\) :: apagar arquivo de mídia
ANCHOR :: avatar :: src/main/java/org/traccar/api/resource/UserResource.java :: @Path\("\{id\}/image"\) :: rotas da foto
ANCHOR :: avatar :: src/main/java/org/traccar/api/resource/UserResource.java :: mediaManager\.deleteFile\(UserAvatar\.DIRECTORY :: foto sai com a conta
ANCHOR :: metrics :: src/main/java/org/traccar/api/resource/MetricsResource.java :: permissionsService\.checkAdmin\(getUserId\(\)\) :: só admin
ANCHOR :: bigint :: schema/changelog-master.xml :: changelog-rdm-bigint-positions\.xml :: include BIGINT
ANCHOR :: bigint :: schema/changelog-rdm-bigint-positions.xml :: MODIFY COLUMN id BIGINT NOT NULL AUTO_INCREMENT :: SQL cru que preserva AUTO_INCREMENT
ANCHOR :: points :: schema/changelog-master.xml :: changelog-rdm-points\.xml :: include tc_points
ANCHOR :: docker :: docker/Dockerfile.rdm :: ^COPY traccar-web/ :: build do traccar-web
ANCHOR :: access-block :: src/main/java/org/traccar/api/AsyncSocketServlet.java :: new AccessBlockSocket\( :: socket com bloqueio
ANCHOR :: access-block :: src/main/java/org/traccar/database/NotificationManager.java :: accessBlockService\.checkSafe\(user\) :: notificação de bloqueado não sai
ANCHOR :: access-block :: src/main/java/org/traccar/api/MediaFilter.java :: accessBlockService\.checkSafe\(loginResult\.getUser\(\)\) :: mídia de bloqueado
ANCHOR :: access-block :: src/main/java/org/traccar/api/MediaFilter.java :: RdmServletError\.accessBlocked\(httpResponse, blocked\) :: 403 da mídia em JSON, sem sendError
ANCHOR :: access-block :: src/main/java/org/traccar/api/resource/UserResource.java :: AccessAttributes\.preserve\(null, entity\) :: add não grava rdm.access.*
ANCHOR :: access-block :: src/main/java/org/traccar/api/resource/UserResource.java :: AccessAttributes\.preserve\(before, entity\) :: update não grava rdm.access.*
ANCHOR :: access-block :: src/main/java/org/traccar/api/resource/UserResource.java :: accessBlockService\.userUpdated\(id\) :: remove avisa o serviço
ANCHOR :: access-block :: src/main/java/org/traccar/api/resource/AccessBlockFilter.java :: @Priority\(Priorities\.USER \+ 100\) :: depois da autenticação
ANCHOR :: access-block :: src/main/java/org/traccar/api/AccessBlockSocket.java :: extends AsyncSocket :: socket derivado
ANCHOR :: rdm-shares :: src/main/java/org/traccar/api/resource/UserResource.java :: @QueryParam\("includeShares"\) boolean includeShares :: parâmetro do GET /users
ANCHOR :: rdm-shares :: src/main/java/org/traccar/api/resource/UserResource.java :: RdmShareService\.hideShares\(storage, conditions, hideShares\) :: esconde usuários de share
ANCHOR :: rdm-shares :: src/main/java/org/traccar/api/resource/UserResource.java :: shareService\.removeOwnerShares\(request, getUserId\(\), id, user\) :: remove do dono apaga os compartilhamentos
ANCHOR :: rdm-shares :: src/main/java/org/traccar/api/resource/RdmShareHistoryFilter.java :: ^@PreMatching :: corte de histórico antes do roteamento
ANCHOR :: rdm-shares :: src/main/java/org/traccar/api/MediaFilter.java :: RdmShareHistoryFilter\.isMediaVisible\(loginResult\.getUser\(\), path\) :: corte de histórico na mídia
ANCHOR :: rdm-shares :: src/main/java/org/traccar/api/MediaFilter.java :: RdmServletError\.notFound\(httpResponse\) :: 404 da mídia em JSON, sem sendError
ANCHOR :: session-origin :: src/main/java/org/traccar/api/resource/RdmSessionOriginFilter.java :: SessionHelper\.ORIGIN_KEY, origin :: grava a origem na chave lida pelo upstream
ANCHOR :: session-user :: src/main/java/org/traccar/api/resource/RdmSessionUserFilter.java :: loginService\.login\(token\) :: mesmo login do SessionResource antes do recurso
ANCHOR :: repo :: .gitignore :: ^local-test\.xml$ :: config local fora do git

WATCH :: ancora :: src/main/java/org/traccar/handler/events/BasePositionEventHandler.java :: (public|protected).*onPosition\( :: contrato da base da Âncora
WATCH :: ancora :: src/main/java/org/traccar/database/CommandsManager.java :: public \w+ sendCommand\( :: engineStop da Âncora
WATCH :: ancora :: src/main/java/org/traccar/ProcessingHandler.java :: ^\s+\w+(Event)?Handler\.class, :: ordem dos handlers
WATCH :: webpush :: src/main/java/org/traccar/notificators/Notificator.java :: public .*\( :: base dos notificators
WATCH :: webpush :: src/main/java/org/traccar/notification/NotificationFormatter.java :: public .*\( :: formatação do texto
WATCH :: webpush :: src/main/java/org/traccar/notification/NotificatorManager.java :: "\w+", Notificator\w+\.class :: Map.of tem limite de 10 pares
WATCH :: notif-padrao :: src/main/java/org/traccar/api/BaseObjectResource.java :: public Response (add|update|remove)\( :: overrides em NotificationResource/UserResource
WATCH :: notif-padrao :: src/main/java/org/traccar/session/cache/CacheManager.java :: public .*(getDeviceNotifications|getNotificationUsers|invalidatePermission|invalidateObject)\( :: cache usado por cópia e filtro
WATCH :: notif-padrao :: src/main/java/org/traccar/broadcast/BroadcastInterface.java :: default .*invalidate\w*\( :: propagação entre nós
WATCH :: notif-padrao :: src/main/java/org/traccar/database/NotificationManager.java :: public void updateEvents\( :: onde o filtro rdm.disabled mora
WATCH :: share :: src/main/java/org/traccar/api/signature/TokenManager.java :: public .*\( :: geração de token do link
WATCH :: share :: src/main/java/org/traccar/api/signature/TokenPurpose.java :: ^\s+[A-Z_]+,?\s*$ :: propósitos de token
WATCH :: share :: src/main/java/org/traccar/api/security/PermissionsService.java :: public .*\( :: checagens usadas por share e bloqueio
WATCH :: share :: src/main/java/org/traccar/model/User.java :: public void set(Email|Login|Temporary)\( :: e-mail-chave do share
WATCH :: avatar :: src/main/java/org/traccar/api/MediaFilter.java :: (loginService\.login\(|public void doFilter\() :: autenticação da mídia
WATCH :: avatar :: src/main/java/org/traccar/database/MediaManager.java :: public .*\( :: API de mídia
WATCH :: metrics :: src/main/java/org/traccar/database/StatisticsManager.java :: public .*messageStoredCount\( :: contador usado no /metrics
WATCH :: metrics :: src/main/java/org/traccar/helper/Log.java :: public static .*getStorageSpace\( :: disco no /metrics
WATCH :: docker :: docker/Dockerfile.alpine :: (^FROM |jlink|--add-modules) :: base e módulos da imagem oficial
WATCH :: docker :: setup/traccar.xml :: ^<(properties|entry) :: config padrão copiada pela imagem
WATCH :: access-block :: src/main/java/org/traccar/api/AsyncSocket.java :: public (AsyncSocket\(|void on\w+\() :: construtor e callbacks do socket
WATCH :: access-block :: src/main/java/org/traccar/session/ConnectionManager.java :: ^\s+void on\w+\( :: UpdateListener (todo onUpdate* precisa de filtro no AccessBlockSocket)
WATCH :: access-block :: src/main/java/org/traccar/helper/SessionHelper.java :: public static .*\( :: login invalida a sessão
WATCH :: access-block :: src/main/java/org/traccar/api/security/UserPrincipal.java :: public UserPrincipal\( :: principal lido pelo filtro
WATCH :: access-block :: src/main/java/org/traccar/api/security/SecurityRequestFilter.java :: @Priority\( :: ordem dos filtros
WATCH :: access-block :: src/main/java/org/traccar/api/ApiResourceConfig.java :: (packages\(|registerClasses\() :: registro dos @Provider por varredura
WATCH :: access-block :: src/main/java/org/traccar/api/security/LoginService.java :: public LoginResult login\( :: identificação do usuário
WATCH :: rdm-shares :: src/main/java/org/traccar/api/resource/PositionResource.java :: ^@Path\( :: corte de histórico por caminho
WATCH :: rdm-shares :: src/main/java/org/traccar/api/resource/ReportResource.java :: ^@Path\( :: corte de histórico por caminho
WATCH :: rdm-shares :: src/main/java/org/traccar/api/resource/StatisticsResource.java :: ^@Path\( :: corte de histórico por caminho
WATCH :: rdm-shares :: src/main/java/org/traccar/storage/query/Condition.java :: class \w+ (extends|implements) :: condições usadas pelo filtro de shares
WATCH :: rdm-shares :: src/main/java/org/traccar/api/resource/UserResource.java :: public Stream<User> get\( :: GET /users com includeShares
WATCH :: rdm-shares :: src/main/java/org/traccar/database/MediaManager.java :: (ofPattern\(|String name = ) :: nome com data que o corte de histórico da mídia lê
WATCH :: session-origin :: src/main/java/org/traccar/helper/SessionHelper.java :: (ORIGIN_KEY =|HttpHeaderNames\.(ORIGIN|HOST)|sessionOrigin\.equals|equalsIgnoreCase) :: regra de origem que o filtro complementa
WATCH :: session-origin :: src/main/java/org/traccar/api/resource/SessionResource.java :: public User get\( :: GET ?token= e "entrar como"
WATCH :: session-origin :: src/main/java/org/traccar/api/security/LoginService.java :: isSessionOriginValid :: onde a regra é aplicada
WATCH :: session-user :: src/main/java/org/traccar/api/resource/SessionResource.java :: (public User get\(|SessionHelper\.userLogin\() :: login por token e entrar como
WATCH :: session-user :: src/main/java/org/traccar/api/security/LoginService.java :: (public LoginResult login\(String token\)|return new LoginResult\(user, tokenData) :: usuário null no token órfão

ACCEPT :: schema-inplace:changelog-6.18.0@23572f1c :: 2026-12-08 tc_points/tc_user_point enfiados no 6.18.0 pelo upstream; compensado por changelog-rdm-points.xml
ACCEPT :: schema-inplace:changelog-4.0-clean@1b1664b8 :: 2026-12-08 4.0-clean nasce com BIGINT em tc_positions/tc_events; só banco novo, bancos existentes cobertos por changelog-rdm-bigint-positions.xml
```
