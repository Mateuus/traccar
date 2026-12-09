#!/usr/bin/env bash
# rdm-sync-check.sh — verificador de sync do fork RDM do Traccar.
#
# Simula (ou confere) o merge de upstream/master num worktree TEMPORÁRIO, sem tocar no
# working tree, no índice, nos branches nem no stash do repositório, e relata o que pode
# quebrar as customizações descritas em RDM-CUSTOMIZATIONS.md:
#   commits novos, conflitos, arquivos tocados dos dois lados, âncoras do manifesto, APIs do
#   upstream vigiadas, changelogs novos e changeSets editados in place, ordem do
#   changelog-master, chaves novas/removidas/padrão mudado em Keys.java, submódulo
#   traccar-web (e se o mirror Mateuus/traccar-web tem o commit), jlink do Dockerfile.rdm e
#   o build completo (compileJava checkstyleMain checkstyleTest test) com os testes RDM à parte.
#
# Uso:
#   scripts/rdm-sync-check.sh                       # prever o próximo merge (falha se houver WIP)
#   scripts/rdm-sync-check.sh --include-wip         # idem, com o WIP do working tree incluído
#   scripts/rdm-sync-check.sh --ignore-wip          # idem, só com o HEAD commitado
#   scripts/rdm-sync-check.sh --since backup-pre-sync-<hash>   # conferir DEPOIS do merge
#
# Opções:
#   --include-wip        inclui o que não está commitado (modificado + não rastreado, respeitando
#                        o .gitignore) como um commit temporário sem ref — nada muda no repo
#   --ignore-wip         ignora o WIP (regras de customização "wip" do manifesto são puladas)
#   --since REF          estado de antes do sync, para comparar (padrão: HEAD = prever)
#   --target REF         o que entra no merge (padrão: upstream/master)
#   --no-fetch           não faz git fetch do upstream nem do traccar-web
#   --skip-build         não roda o gradle (só análise estática; relatório fica em atenção)
#   --keep-worktree      não apaga o worktree temporário no fim (para inspecionar)
#   -o, --output FILE    relatório markdown (padrão: build/rdm-sync-check/rdm-sync-check-<data>.md)
#   --jdk DIR            JDK 21+ (padrão: $RDM_JDK, /home/mateuus/jdk21 ou o java do PATH)
#
# Saída: 0 = ok; 1 = atenção (revisar e explicar no relatório do sync); 2 = quebra
# (conflito, build/checkstyle/teste vermelho, âncora sumiu, changeSet publicado editado,
# ordem do changelog-master); 3 = não rodou (pré-condição/uso).

set -uo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO=$(git -C "$SCRIPT_DIR/.." rev-parse --show-toplevel 2>/dev/null) || { echo "rdm-sync-check: não achei o repositório" >&2; exit 3; }
MANIFEST="$REPO/RDM-CUSTOMIZATIONS.md"
UPSTREAM_REMOTE=${RDM_UPSTREAM_REMOTE:-upstream}
TARGET="$UPSTREAM_REMOTE/master"
SINCE=HEAD
WIP_MODE=fail
DO_FETCH=1
DO_BUILD=1
KEEP=0
OUT=""
JDK=${RDM_JDK:-}
MIRROR_URL=${RDM_WEB_MIRROR_URL:-https://github.com/Mateuus/traccar-web.git}
WEB_UPSTREAM_URL=${RDM_WEB_UPSTREAM_URL:-https://github.com/traccar/traccar-web.git}
CACHE_DIR=${XDG_CACHE_HOME:-$HOME/.cache}/rdm-sync-check
# Arquivos do próprio verificador: não contam como WIP enquanto não forem commitados.
SELF_PATHS=("RDM-CUSTOMIZATIONS.md" "scripts/rdm-sync-check.sh")

die() { echo "rdm-sync-check: $*" >&2; exit 3; }
log() { echo "[rdm-sync-check] $*" >&2; }

while [ $# -gt 0 ]; do
    case "$1" in
        --include-wip) WIP_MODE=include ;;
        --ignore-wip) WIP_MODE=ignore ;;
        --since) SINCE=${2:?}; shift ;;
        --target) TARGET=${2:?}; shift ;;
        --no-fetch) DO_FETCH=0 ;;
        --skip-build) DO_BUILD=0 ;;
        --keep-worktree) KEEP=1 ;;
        -o|--output) OUT=${2:?}; shift ;;
        --jdk) JDK=${2:?}; shift ;;
        -h|--help) sed -n '2,36p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "opção desconhecida: $1 (use --help)" ;;
    esac
    shift
done

command -v python3 >/dev/null || die "python3 não encontrado"
[ -f "$MANIFEST" ] || die "manifesto não encontrado: $MANIFEST"

# ── JDK 21+ ──────────────────────────────────────────────────────────────────
java_major() { "$1/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1; }
if [ "$DO_BUILD" = 1 ]; then
    if [ -z "$JDK" ]; then
        for candidate in /home/mateuus/jdk21 "${JAVA_HOME:-}" "$(dirname "$(dirname "$(readlink -f "$(command -v java 2>/dev/null || echo /nonexistent)")")")"; do
            if [ -n "$candidate" ] && [ -x "$candidate/bin/java" ] && [ "$(java_major "$candidate")" -ge 21 ] 2>/dev/null; then
                JDK=$candidate; break
            fi
        done
    fi
    [ -n "$JDK" ] && [ -x "$JDK/bin/java" ] || die "JDK 21+ não encontrado. Baixe o Temurin 21 (https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jdk/hotspot/normal/eclipse) para /home/mateuus/jdk21 ou passe --jdk"
    [ "$(java_major "$JDK")" -ge 21 ] 2>/dev/null || die "JDK em $JDK não é 21+"
fi

# ── Fetch ────────────────────────────────────────────────────────────────────
FETCH_STATUS=skipped
if [ "$DO_FETCH" = 1 ]; then
    log "git fetch $UPSTREAM_REMOTE --tags"
    if git -C "$REPO" fetch "$UPSTREAM_REMOTE" --tags --quiet 2>/dev/null; then FETCH_STATUS=ok; else FETCH_STATUS=failed; log "fetch falhou; seguindo com a ref local"; fi
fi

HEAD_SHA=$(git -C "$REPO" rev-parse HEAD) || die "HEAD inválido"
BRANCH=$(git -C "$REPO" rev-parse --abbrev-ref HEAD)
TARGET_SHA=$(git -C "$REPO" rev-parse --verify -q "$TARGET^{commit}") || die "ref alvo inválida: $TARGET"
SINCE_SHA=$(git -C "$REPO" rev-parse --verify -q "$SINCE^{commit}") || die "ref --since inválida: $SINCE"

# ── WIP ──────────────────────────────────────────────────────────────────────
WIP_LIST=$(git -C "$REPO" status --porcelain=v1 --untracked-files=all | while IFS= read -r line; do
    path=${line:3}
    skip=0
    for self in "${SELF_PATHS[@]}"; do [ "$path" = "$self" ] && skip=1; done
    [ "$skip" = 0 ] && echo "$line"
done)
WIP_COUNT=0
[ -n "$WIP_LIST" ] && WIP_COUNT=$(printf '%s\n' "$WIP_LIST" | wc -l)
if [ "$WIP_COUNT" -gt 0 ] && [ "$WIP_MODE" = fail ]; then
    echo "rdm-sync-check: há $WIP_COUNT arquivo(s) não commitado(s) no working tree:" >&2
    printf '%s\n' "$WIP_LIST" | sed 's/^/    /' >&2
    echo "Escolha: --include-wip (testa o merge COM o WIP, sem mexer nele) ou --ignore-wip (só o HEAD)." >&2
    exit 3
fi

WORK=$(mktemp -d "${TMPDIR:-/tmp}/rdm-sync-check.XXXXXX") || die "mktemp falhou"
WT="$WORK/wt"
cleanup() {
    if [ "$KEEP" = 1 ]; then
        log "worktree mantido em $WT (remova com: git -C $REPO worktree remove --force $WT)"
        return
    fi
    if [ -d "$WT" ]; then git -C "$REPO" worktree remove --force "$WT" >/dev/null 2>&1; fi
    git -C "$REPO" worktree prune >/dev/null 2>&1
    rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 3' INT TERM

BASE_SHA=$HEAD_SHA
WIP_INCLUDED=0
if [ "$WIP_COUNT" -gt 0 ] && [ "$WIP_MODE" = include ]; then
    # Snapshot do working tree num índice temporário: não toca no índice real, no stash nem em refs.
    GIT_DIR_ABS=$(git -C "$REPO" rev-parse --absolute-git-dir)
    cp "$GIT_DIR_ABS/index" "$WORK/index" || die "não consegui copiar o índice"
    GIT_INDEX_FILE="$WORK/index" git -C "$REPO" add -A -- . || die "snapshot do WIP falhou"
    # O `add -A` grava o commit em que o submódulo está CHECADO localmente (pode estar velho);
    # o ponteiro do snapshot tem de ser o do HEAD, senão o relatório do submódulo mente.
    git -C "$REPO" ls-tree -r HEAD | awk '$2 == "commit" {print $3 "\t" $4}' | while IFS=$'\t' read -r sub_sha sub_path; do
        GIT_INDEX_FILE="$WORK/index" git -C "$REPO" update-index --cacheinfo "160000,$sub_sha,$sub_path"
    done
    WIP_TREE=$(GIT_INDEX_FILE="$WORK/index" git -C "$REPO" write-tree) || die "write-tree falhou"
    BASE_SHA=$(GIT_AUTHOR_NAME=rdm-sync-check GIT_AUTHOR_EMAIL=rdm-sync-check@localhost \
        GIT_COMMITTER_NAME=rdm-sync-check GIT_COMMITTER_EMAIL=rdm-sync-check@localhost \
        git -C "$REPO" commit-tree "$WIP_TREE" -p "$HEAD_SHA" -m "rdm-sync-check: snapshot do WIP") || die "commit-tree falhou"
    WIP_INCLUDED=1
    log "WIP incluído como commit temporário ${BASE_SHA:0:10} (sem ref)"
fi

# Base de comparação "antes": o snapshot (prever) ou o --since (conferir depois do merge).
if [ "$SINCE_SHA" = "$HEAD_SHA" ]; then BEFORE_SHA=$BASE_SHA; else BEFORE_SHA=$SINCE_SHA; fi

log "worktree temporário em $WT"
git -C "$REPO" worktree add --detach --quiet "$WT" "$BASE_SHA" || die "git worktree add falhou"

# ── Merge ────────────────────────────────────────────────────────────────────
MERGE_LOG="$WORK/merge.log"
log "merge --no-commit de ${TARGET_SHA:0:10}"
git -C "$WT" -c rerere.enabled=false -c user.name=rdm-sync-check -c user.email=rdm-sync-check@localhost \
    merge --no-commit --no-ff "$TARGET_SHA" >"$MERGE_LOG" 2>&1
MERGE_RC=$?
CONFLICTS=$(git -C "$WT" diff --name-only --diff-filter=U)
if git -C "$WT" rev-parse -q --verify MERGE_HEAD >/dev/null; then MERGE_STATE=merged; else MERGE_STATE=uptodate; fi
[ -n "$CONFLICTS" ] && MERGE_STATE=conflict

# ── Build ────────────────────────────────────────────────────────────────────
GRADLE_LOG="$WORK/gradle.log"
GRADLE_RC=-1
BUILD_STATE=skipped
if [ "$DO_BUILD" = 1 ] && [ "$MERGE_STATE" != conflict ]; then
    log "gradle compileJava checkstyleMain checkstyleTest test (JDK $JDK) — log em $GRADLE_LOG"
    (cd "$WT" && JAVA_HOME="$JDK" ./gradlew --no-daemon --continue --console=plain \
        compileJava checkstyleMain checkstyleTest test) >"$GRADLE_LOG" 2>&1
    GRADLE_RC=$?
    BUILD_STATE=ran
elif [ "$MERGE_STATE" = conflict ]; then
    BUILD_STATE=conflict
fi

# ── Relatório ────────────────────────────────────────────────────────────────
if [ -z "$OUT" ]; then
    mkdir -p "$REPO/build/rdm-sync-check"
    OUT="$REPO/build/rdm-sync-check/rdm-sync-check-$(date +%Y%m%d-%H%M%S).md"
fi
mkdir -p "$(dirname "$OUT")"
[ -f "$GRADLE_LOG" ] && cp "$GRADLE_LOG" "${OUT%.md}.gradle.log"

HELPER="$WORK/helper.py"
cat >"$HELPER" <<'PYEOF'
import copy, fnmatch, glob, hashlib, json, os, re, subprocess, sys
import xml.etree.ElementTree as ET
from datetime import datetime

A = json.loads(sys.argv[1])
REPO, WT, MANIFEST = A["repo"], A["wt"], A["manifest"]
BEFORE, TARGET, SINCE, HEAD = A["before"], A["target"], A["since"], A["head"]
LEVELS = {"ok": 0, "info": 0, "warn": 1, "fail": 2}
LABEL = {"ok": "OK", "info": "INFO", "warn": "ATENÇÃO", "fail": "QUEBRA", "accepted": "ACEITO"}
findings = []   # (level, check_id, title)
sections = []   # (title, lines)


def git(*args, cwd=REPO, ok=(0,)):
    p = subprocess.run(["git", "-C", cwd, *args], capture_output=True, text=True)
    if p.returncode not in ok:
        return None
    return p.stdout


def show(rev, path):
    out = git("show", f"{rev}:{path}", ok=(0,))
    return out


def wt_read(path):
    full = os.path.join(WT, path)
    if not os.path.isfile(full):
        return None
    with open(full, encoding="utf-8", errors="replace") as f:
        return f.read()


def add(level, check_id, title):
    findings.append([level, check_id, title])


def section(title, lines):
    sections.append((title, lines))


# ── manifesto ────────────────────────────────────────────────────────────────
text = open(MANIFEST, encoding="utf-8").read()
m = re.search(r"```rdm-sync\n(.*?)```", text, re.S)
customs, owns, anchors, watches, accepts = {}, [], [], [], {}
if not m:
    add("fail", "manifest", "bloco ```rdm-sync``` não encontrado no manifesto")
else:
    for raw in m.group(1).splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = [p.strip() for p in line.split(" :: ")]
        kind = parts[0]
        if kind == "CUSTOM" and len(parts) >= 4:
            customs[parts[1]] = {"state": parts[2], "name": parts[3]}
        elif kind == "OWN" and len(parts) >= 3:
            owns.append((parts[1], parts[2]))
        elif kind == "ANCHOR" and len(parts) >= 5:
            anchors.append((parts[1], parts[2], parts[3], parts[4]))
        elif kind == "WATCH" and len(parts) >= 5:
            watches.append((parts[1], parts[2], parts[3], parts[4]))
        elif kind == "ACCEPT" and len(parts) >= 3:
            accepts[parts[1]] = parts[2]
        else:
            add("warn", "manifest", f"linha do manifesto não entendida: `{line}`")
WIP_INCLUDED = A["wip_included"] == "1"


def active(cid):
    c = customs.get(cid)
    if c is None:
        return True
    return c["state"] != "wip" or WIP_INCLUDED or A["wip_count"] == "0"


def customs_of(path):
    ids = set()
    for cid, pattern in owns:
        if fnmatch.fnmatch(path, pattern):
            ids.add(cid)
    for cid, f, _, _ in anchors:
        if f == path:
            ids.add(cid)
    return ids


def watched_by(path):
    return {cid for cid, f, _, _ in watches if f == path}


# ── contexto e commits ───────────────────────────────────────────────────────
mb = (git("merge-base", SINCE, TARGET) or "").strip()
commits = (git("log", "--no-merges", "--format=%h %ad %s", "--date=short", f"{SINCE}..{TARGET}") or "").splitlines()
describe = (git("describe", "--tags", TARGET) or "?").strip()
last_tag = (git("describe", "--tags", "--abbrev=0", TARGET) or "?").strip()
up_changed = [l for l in (git("diff", "--name-only", mb, TARGET) or "").splitlines() if l]

ctx = [
    f"- Repositório: `{REPO}` (branch `{A['branch']}`, HEAD `{HEAD[:10]}`)",
    f"- Alvo: `{A['target_ref']}` = `{TARGET[:10]}` ({describe}; última tag {last_tag}); fetch: {A['fetch']}",
    f"- Antes (`--since`): `{A['since_ref']}` = `{SINCE[:10]}`; merge-base com o alvo `{mb[:10]}`",
    f"- WIP no working tree: {A['wip_count']} arquivo(s); "
    + ("**incluído** como snapshot `" + A["base"][:10] + "`" if WIP_INCLUDED else ("ignorado (regras `wip` puladas)" if A["wip_count"] != "0" else "nenhum")),
    f"- Commits do upstream em `{A['since_ref']}..{A['target_ref']}` (sem merges): **{len(commits)}**; arquivos alterados pelo upstream: {len(up_changed)}",
]
section("Contexto", ctx)
if commits:
    lines = [f"    {c}" for c in commits[:150]]
    if len(commits) > 150:
        lines.append(f"    … e mais {len(commits) - 150}")
    section(f"Commits novos do upstream ({len(commits)})", ["```"] + [l.strip() for l in lines] + ["```"])
else:
    section("Commits novos do upstream", ["Nenhum: o fork já contém o alvo."])

# ── merge ────────────────────────────────────────────────────────────────────
merge_lines = []
conflicts = [c for c in A["conflicts"].split("\n") if c]
if A["merge_state"] == "uptodate":
    merge_lines.append("Merge: nada a fazer (já em dia com o alvo).")
elif A["merge_state"] == "merged":
    merge_lines.append("Merge: **limpo** (sem conflito do git — isso não garante build verde, ver abaixo).")
else:
    merge_lines.append(f"Merge: **{len(conflicts)} conflito(s)**:")
    for c in conflicts:
        cs = customs_of(c)
        merge_lines.append(f"- `{c}`" + (f" — customização: {', '.join(sorted(cs))}" if cs else ""))
    add("fail", "merge-conflict", f"{len(conflicts)} conflito(s) no merge: " + ", ".join(conflicts))
section("Merge", merge_lines)

# ── arquivos RDM (diferença entre o resultado e o alvo) ──────────────────────
rdm_added, rdm_modified, rdm_deleted = [], [], []
for line in (git("diff", "--name-status", "--no-renames", TARGET, cwd=WT) or "").splitlines():
    st, _, path = line.partition("\t")
    if path == "traccar-web":
        continue
    if st.startswith("A"):
        rdm_added.append(path)
    elif st.startswith("D"):
        rdm_deleted.append(path)
    else:
        rdm_modified.append(path)
# arquivos não rastreados no worktree (não deveria haver) contam como nossos
for path in (git("ls-files", "--others", "--exclude-standard", cwd=WT) or "").splitlines():
    rdm_added.append(path)

# ── arquivos tocados dos dois lados / ganchos em arquivos que o upstream mudou
both = sorted(set(rdm_modified) & set(up_changed))
hook_files = sorted({f for _, f, _, _ in anchors} | {f for _, f, _, _ in watches})
touched = sorted(set(hook_files) & set(up_changed))
lines = []
if both or touched:
    lines.append("| Arquivo | Customizações | Papel | Mudança do upstream |")
    lines.append("|---|---|---|---|")
    for f in sorted(set(both) | set(touched)):
        stat = (git("diff", "--shortstat", mb, TARGET, "--", f) or "").strip() or "-"
        roles = []
        if f in rdm_modified:
            roles.append("arquivo do upstream modificado pela RDM")
        if any(af == f for _, af, _, _ in anchors):
            roles.append("tem âncora")
        if watched_by(f):
            roles.append("API vigiada")
        cs = customs_of(f) | watched_by(f)
        lines.append(f"| `{f}` | {', '.join(sorted(cs)) or '-'} | {'; '.join(roles)} | {stat} |")
    if both:
        add("warn", "both-sides", f"{len(both)} arquivo(s) alterado(s) pela RDM e pelo upstream: revisar o resultado do merge ("
            + ", ".join(os.path.basename(b) for b in both) + ")")
else:
    lines.append("Nenhum arquivo com gancho RDM ou API vigiada foi alterado pelo upstream neste intervalo.")
section("Arquivos com gancho RDM ou API vigiada alterados pelo upstream", lines)

# ── âncoras ──────────────────────────────────────────────────────────────────
lines = ["| Customização | Arquivo | Âncora | Resultado |", "|---|---|---|---|"]
anchor_fail = 0
for cid, f, rx, desc in anchors:
    if not active(cid):
        lines.append(f"| {cid} | `{f}` | {desc} | pulada (WIP fora) |")
        continue
    content = wt_read(f)
    if content is None:
        ok = False
        res = "**arquivo sumiu**"
    else:
        try:
            if rx.startswith("(?s)"):
                ok = re.search(rx, content) is not None
            else:
                ok = any(re.search(rx, l) for l in content.splitlines())
        except re.error as e:
            ok, res = False, f"regex inválida: {e}"
        else:
            res = "ok" if ok else "**não encontrada**"
    if not ok:
        anchor_fail += 1
        add("fail", f"anchor:{cid}", f"âncora de `{cid}` não encontrada em `{f}`: {desc}")
    lines.append(f"| {cid} | `{f}` | {desc} | {res} |")
lines.insert(0, f"{len(anchors)} âncora(s); {anchor_fail} falha(s)."
             + (" Arquivos em conflito são lidos com os marcadores: confira de novo depois de resolver.\n" if conflicts else "\n"))
section("Âncoras do manifesto (no resultado do merge)", lines)

# ── APIs vigiadas ────────────────────────────────────────────────────────────
def signatures(content, rx):
    out = []
    if content is None:
        return out
    ls = content.splitlines()
    for i, l in enumerate(ls):
        if re.search(rx, l):
            # a assinatura segue nas linhas seguintes enquanto houver parêntese aberto
            block = [l.strip()]
            depth = l.count("(") - l.count(")")
            j = i
            while depth > 0 and j - i < 12 and j + 1 < len(ls):
                j += 1
                block.append(ls[j].strip())
                depth += ls[j].count("(") - ls[j].count(")")
            out.append(re.sub(r"\s+", " ", " ".join(block)).replace("( ", "("))
    return out


lines = []
watch_changes = 0
for cid, f, rx, why in watches:
    if not active(cid):
        continue
    before = show(BEFORE, f)
    after = wt_read(f)
    if after is None:
        if before is not None:
            add("warn", f"watch:{cid}", f"arquivo vigiado `{f}` sumiu ({why})")
            lines.append(f"- **{cid}** `{f}`: arquivo sumiu no resultado ({why})")
            watch_changes += 1
        else:
            add("warn", "manifest-stale", f"WATCH aponta para arquivo inexistente: `{f}`")
        continue
    sb, sa = signatures(before, rx), signatures(after, rx)
    if not sa:
        add("warn", "manifest-stale", f"WATCH sem nenhuma linha casando em `{f}` (regex `{rx}` envelheceu?)")
    if sorted(sb) != sorted(sa):
        watch_changes += 1
        removed = [s for s in sb if s not in sa]
        added = [s for s in sa if s not in sb]
        add("warn", f"watch:{cid}", f"API vigiada mudou em `{os.path.basename(f)}` ({why})")
        lines.append(f"- **{cid}** `{f}` — {why}")
        if removed or added:
            lines.append("  ```diff")
            lines += [f"  - {s}" for s in removed] + [f"  + {s}" for s in added]
            lines.append("  ```")
        else:
            lines.append("  (mesmas linhas, ordem diferente)")
if not lines:
    lines = [f"Nenhuma das {len(watches)} APIs vigiadas mudou."]
section("APIs do upstream vigiadas", lines)

# ── manifesto desatualizado ──────────────────────────────────────────────────
anchor_files = {f for _, f, _, _ in anchors}
drift = []
for path in sorted(set(rdm_added)):
    if not any(fnmatch.fnmatch(path, p) for _, p in owns):
        drift.append(f"- `{path}` — arquivo só nosso sem `OWN` no manifesto")
for path in sorted(set(rdm_modified)):
    if path in anchor_files or any(fnmatch.fnmatch(path, p) for _, p in owns):
        continue
    drift.append(f"- `{path}` — arquivo do upstream modificado sem `ANCHOR`/`OWN` (gancho não documentado)")
for path in sorted(set(rdm_deleted)):
    drift.append(f"- `{path}` — arquivo do upstream apagado no fork")
if drift:
    add("warn", "manifest-drift", f"{len(drift)} arquivo(s) RDM fora do manifesto")
section("Cobertura do manifesto", [f"Arquivos RDM no resultado: {len(set(rdm_added))} só nossos, {len(set(rdm_modified))} do upstream modificados, {len(rdm_deleted)} apagados."]
        + (drift or ["Todos cobertos por `OWN`/`ANCHOR`."]))

# ── schema ───────────────────────────────────────────────────────────────────
def parse_changesets(xml_text):
    try:
        root = ET.fromstring(xml_text)
    except ET.ParseError as e:
        return None, str(e)
    out = {}
    for cs in root.iter():
        if cs.tag.endswith("changeSet"):
            key = (cs.get("id"), cs.get("author"))
            c = copy.deepcopy(cs)
            for el in c.iter():
                el.text = el.text.strip() if el.text and el.text.strip() else None
                el.tail = None
            ET.indent(c)
            s = ET.tostring(c, encoding="unicode")
            s = re.sub(r"ns\d+:|xmlns(:ns\d+)?=\"[^\"]*\"\s*", "", s)
            out[key] = (s, cs)
    return out, None


def ops_summary(cs):
    ops, risky = [], []
    for child in cs:
        tag = child.tag.split("}")[-1]
        if tag in ("preConditions", "comment", "rollback", "validCheckSum"):
            if tag == "preConditions":
                dbms = [e.get("type") for e in child.iter() if e.tag.endswith("dbms")]
                if dbms:
                    ops.append("precondition dbms=" + ",".join(d for d in dbms if d))
            continue
        table = child.get("tableName") or ""
        col = child.get("columnName") or ""
        desc = tag + (f" {table}" if table else "") + (f".{col}" if col else "")
        if tag == "sql":
            sql = re.sub(r"\s+", " ", (child.text or "").strip())
            desc += f": `{sql[:160]}`"
            if re.search(r"\b(UPDATE|DELETE|ALTER|DROP|MODIFY)\b", sql, re.I):
                risky.append(desc)
        if tag == "modifyDataType" and col.lower() == "id":
            risky.append(desc + " (em autoincrement no MySQL perde o AUTO_INCREMENT)")
        elif tag in ("dropIndex", "dropTable", "dropColumn", "update", "delete", "modifyDataType", "renameColumn", "dropForeignKeyConstraint", "addNotNullConstraint", "dropUniqueConstraint"):
            risky.append(desc)
        ops.append(desc)
    return ops, risky


def list_schema_before():
    out = git("ls-tree", "--name-only", BEFORE, "schema/") or ""
    return {os.path.basename(p) for p in out.splitlines() if p.endswith(".xml")}


before_files = list_schema_before()
after_files = {os.path.basename(p) for p in glob.glob(os.path.join(WT, "schema", "*.xml"))}
lines = []
new_files = sorted(after_files - before_files)
gone_files = sorted(before_files - after_files)
if new_files:
    lines.append("Changelogs novos: " + ", ".join(f"`{n}`" for n in new_files))
if gone_files:
    lines.append("Changelogs removidos: " + ", ".join(f"`{n}`" for n in gone_files))
    add("warn", "schema-removed", "changelog removido: " + ", ".join(gone_files))
new_cs, edited_cs, removed_cs = [], [], []
for name in sorted(after_files | before_files):
    if name == "changelog-master.xml":
        continue
    b_txt = show(BEFORE, f"schema/{name}")
    a_txt = wt_read(f"schema/{name}")
    if b_txt == a_txt:
        continue
    b, berr = parse_changesets(b_txt) if b_txt else ({}, None)
    a, aerr = parse_changesets(a_txt) if a_txt else ({}, None)
    if berr or aerr:
        add("warn", "schema-parse", f"não consegui ler `{name}`: {berr or aerr}")
        continue
    for key in a:
        if key not in b:
            new_cs.append((name, key, a[key][1]))
        elif a[key][0] != b[key][0]:
            edited_cs.append((name, key, b[key][0], a[key][0], a[key][1]))
    for key in b:
        if key not in a:
            removed_cs.append((name, key))
import difflib
for name, key, cs in new_cs:
    ops, risky = ops_summary(cs)
    lines.append(f"- **novo** `{name}` changeSet `{key[0]}` ({key[1]}): " + "; ".join(ops))
    for r in risky:
        lines.append(f"  - risco em banco com dados: {r}")
if new_cs:
    add("warn", "schema-new", f"{len(new_cs)} changeSet(s) novo(s) — migração em dev/prod: levar ao rdm-traccar-ops antes do deploy")
for name, key, b, a, cs in edited_cs:
    lines.append(f"- **EDITADO IN PLACE** `{name}` changeSet `{key[0]}` ({key[1]}) — banco que já rodou este changeSet NÃO recebe a mudança (o Traccar limpa checksums, então nada avisa). Compensar com `changelog-rdm-*.xml`:")
    lines.append("  ```diff")
    diff = list(difflib.unified_diff(b.splitlines(), a.splitlines(), lineterm="", n=1))[2:]
    lines += ["  " + d for d in diff[:60]]
    if len(diff) > 60:
        lines.append(f"  … ({len(diff) - 60} linhas a mais)")
    lines.append("  ```")
    digest = hashlib.sha1(a.encode()).hexdigest()[:8]
    add("fail", f"schema-inplace:{key[0]}@{digest}", f"changeSet publicado `{key[0]}` editado in place em `{name}`"
        " (depois de compensar, registre `ACCEPT :: schema-inplace:" + key[0] + "@" + digest + " :: <motivo>` no manifesto)")
for name, key in removed_cs:
    lines.append(f"- **removido** `{name}` changeSet `{key[0]}` ({key[1]})")
    add("warn", "schema-removed", f"changeSet `{key[0]}` removido de `{name}`")

# ordem e cobertura do changelog-master
master = wt_read("schema/changelog-master.xml")
includes = []
if master:
    try:
        root = ET.fromstring(master)
        includes = [e.get("file") for e in root.iter() if e.tag.endswith("include")]
    except ET.ParseError as e:
        add("fail", "changelog-order", f"changelog-master.xml ilegível: {e}")
first_rdm = next((i for i, f in enumerate(includes) if f and f.startswith("changelog-rdm-")), None)
if first_rdm is not None:
    after_rdm = [f for f in includes[first_rdm:] if not f.startswith("changelog-rdm-")]
    if after_rdm:
        add("fail", "changelog-order", "include do upstream depois do bloco RDM: " + ", ".join(after_rdm))
        lines.append("- **ordem errada** no changelog-master: " + ", ".join(after_rdm) + " depois de `changelog-rdm-*`")
    else:
        lines.append(f"- changelog-master: {len(includes)} includes, bloco RDM por último ({', '.join(f for f in includes if f.startswith('changelog-rdm-'))}).")
missing_inc = [f for f in includes if f and not os.path.isfile(os.path.join(WT, "schema", f))]
if missing_inc:
    add("fail", "changelog-order", "include para arquivo inexistente: " + ", ".join(missing_inc))
not_included = sorted(n for n in after_files if n.startswith("changelog-rdm-") and n not in includes)
if not_included:
    add("fail", "changelog-order", "changelog RDM fora do changelog-master: " + ", ".join(not_included))
versioned = sorted(n for n in after_files if re.match(r"changelog-\d", n) and n not in includes and n != "changelog-master.xml")
if versioned:
    lines.append("- changelogs do upstream que não estão no master (normal se forem incluídos por outro): " + ", ".join(versioned))
if not new_cs and not edited_cs and not removed_cs and not new_files:
    lines.insert(0, "Nenhuma mudança de schema neste intervalo.")
section("Schema (Liquibase)", lines)

# ── Keys.java ────────────────────────────────────────────────────────────────
KEY_RX = re.compile(r"public static final ConfigKey<(.+?)>\s+(\w+)\s*=\s*new\s+(\w+)\(\s*\"([^\"]+)\"\s*,\s*(List\.of\([^)]*\))(.*?)\);\s*\n", re.S)


def parse_keys(src):
    out = {}
    for mm in KEY_RX.finditer(src or ""):
        default = re.sub(r"\s+", " ", mm.group(6)).strip().lstrip(",").strip()
        types = re.sub(r"\s+", " ", mm.group(5)).replace("KeyType.", "")
        out[mm.group(4)] = {"const": mm.group(2), "types": types, "default": default or "(sem padrão: false/0/null)"}
    return out


kb = parse_keys(show(BEFORE, "src/main/java/org/traccar/config/Keys.java"))
ka = parse_keys(wt_read("src/main/java/org/traccar/config/Keys.java"))
lines = []
added_k = sorted(set(ka) - set(kb))
removed_k = sorted(set(kb) - set(ka))
changed_k = sorted(k for k in set(ka) & set(kb) if ka[k] != kb[k])
for k in added_k:
    lines.append(f"- **nova** `{k}` ({ka[k]['const']}, {ka[k]['types']}, padrão `{ka[k]['default']}`)")
for k in removed_k:
    lines.append(f"- **removida** `{k}` ({kb[k]['const']}) — se estiver no traccar.xml/env de dev/prod passa a ser ignorada")
for k in changed_k:
    lines.append(f"- **mudou** `{k}`: tipos {kb[k]['types']} → {ka[k]['types']}; padrão `{kb[k]['default']}` → `{ka[k]['default']}`")
if added_k or removed_k or changed_k:
    add("warn", "keys", f"Keys.java: {len(added_k)} nova(s), {len(removed_k)} removida(s), {len(changed_k)} alterada(s) — conferir config de dev/prod")
else:
    lines.append(f"Nenhuma chave nova, removida ou com padrão alterado ({len(ka)} chaves lidas).")
if len(ka) < 100:
    add("warn", "keys-parse", f"só {len(ka)} chaves lidas de Keys.java — o parser pode ter envelhecido")
section("Chaves de configuração (Keys.java)", lines)

# ── submódulo traccar-web ────────────────────────────────────────────────────
lines = []
sb = (git("ls-tree", BEFORE, "traccar-web") or "").split()
sb = sb[2] if len(sb) >= 3 else None
sa_out = (git("ls-files", "-s", "traccar-web", cwd=WT) or "").split("\n")
sa = None
for l in sa_out:
    p = l.split()
    if len(p) >= 4:
        sa = p[1]
        if p[2] == "0":
            break
lines.append(f"Ponteiro: `{(sb or '?')[:10]}` → `{(sa or '?')[:10]}`" + (" (sem mudança)" if sb == sa else " (**mudou**)"))
cache = A["web_cache"]
if A["web_status"] != "ok":
    add("warn", "web-mirror-unknown", "não consegui consultar Mateuus/traccar-web (" + A["web_status"] + ")")
    lines.append("Mirror: não consultado (" + A["web_status"] + ").")
elif sa:
    def cg(*args):
        return git(*args, cwd=cache, ok=(0, 1))
    has = subprocess.run(["git", "-C", cache, "merge-base", "--is-ancestor", sa, "refs/mirror/master"], capture_output=True).returncode == 0
    exists = subprocess.run(["git", "-C", cache, "cat-file", "-e", sa + "^{commit}"], capture_output=True).returncode == 0
    behind = (cg("rev-list", "--count", "refs/mirror/master..refs/webup/master") or "?").strip()
    ahead = (cg("rev-list", "--count", "refs/webup/master..refs/mirror/master") or "?").strip()
    lines.append(f"Mirror `Mateuus/traccar-web` master: {behind} commit(s) atrás e {ahead} à frente do `traccar/traccar-web`.")
    if has:
        lines.append(f"O mirror **contém** `{sa[:10]}` → `docker/Dockerfile.rdm` consegue inicializar o submódulo.")
    else:
        add("warn", "web-mirror-missing", f"Mateuus/traccar-web não contém `{sa[:10]}` — ff do mirror antes de buildar Dockerfile.rdm")
        lines.append(f"O mirror **NÃO contém** `{sa[:10]}`" + ("" if exists else " (commit nem existe no upstream do web)") + " — fazer o ff do mirror (clone, fetch traccar/traccar-web, merge --ff-only, push SSH).")
    if ahead not in ("0", "?"):
        add("warn", "web-mirror-diverged", f"Mateuus/traccar-web tem {ahead} commit(s) próprios — deveria ser mirror puro")
    # compatibilidade do traccar-web com o ShareResource da RDM
    if exists:
        names = [n for n in (cg("ls-tree", "-r", "--name-only", sa, "src") or "").splitlines() if re.search(r"share", n, re.I)]
        share_lines = []
        json_risk = []
        for n in names:
            src = cg("show", f"{sa}:{n}") or ""
            ls = src.splitlines()
            for i, l in enumerate(ls):
                if "api/share" in l:
                    share_lines.append(f"`{n}:{i + 1}` {l.strip()[:140]}")
                    window = "\n".join(ls[i:i + 8])
                    if re.search(r"\.json\(\)", window):
                        json_risk.append(f"`{n}:{i + 1}`")
            if sb and sb != sa:
                old = cg("show", f"{sb}:{n}")
                if old is not None and old != src:
                    add("warn", "web-share-changed", f"`{n}` mudou no traccar-web ({sb[:8]}→{sa[:8]}): conferir contra o ShareResource RDM")
        if share_lines:
            lines.append("Uso de `/api/share` no traccar-web do ponteiro:")
            lines += ["- " + s for s in share_lines]
        if json_risk:
            add("warn", "web-share-json", "traccar-web do ponteiro lê JSON de /api/share (" + ", ".join(json_risk) + "); o ShareResource RDM devolve texto/lista — tela de share do traccar-web quebra na imagem Dockerfile.rdm")
section("Submódulo traccar-web", lines)

# ── Dockerfile.rdm x imagem oficial ─────────────────────────────────────────
lines = []
rdm_df = wt_read("docker/Dockerfile.rdm") or ""
off_df = wt_read("docker/Dockerfile.alpine") or ""
mods = lambda s: sorted(set(",".join(re.findall(r"--add-modules\s+(\S+)", s)).split(","))) if s else []
jre = lambda s: sorted(set(re.findall(r"eclipse-temurin:(\d+)", s)))
mr, mo = [m for m in mods(rdm_df) if m], [m for m in mods(off_df) if m]
lines.append(f"jlink RDM: `{','.join(mr) or '?'}` (Temurin {','.join(jre(rdm_df)) or '?'})")
lines.append(f"jlink oficial (Dockerfile.alpine): `{','.join(mo) or '?'}` (Temurin {','.join(jre(off_df)) or '?'})")
if mo and set(mo) - set(mr):
    add("warn", "docker-jlink", "módulos do jlink oficial faltando no Dockerfile.rdm: " + ", ".join(sorted(set(mo) - set(mr))))
section("Imagem Docker", lines)

# ── build ────────────────────────────────────────────────────────────────────
lines = []
rdm_files = set(rdm_added) | set(rdm_modified)
rdm_test_classes = set()
for p in rdm_added:
    if p.startswith("src/test/java/") and p.endswith(".java"):
        rdm_test_classes.add(p[len("src/test/java/"):-5].replace("/", "."))
if A["build_state"] == "skipped":
    add("warn", "build-skipped", "build não executado (--skip-build): nada garante que compila")
    lines.append("Build não executado (`--skip-build`).")
elif A["build_state"] == "conflict":
    lines.append("Build não executado: há conflitos.")
else:
    rc = int(A["gradle_rc"])
    log_txt = open(A["gradle_log"], encoding="utf-8", errors="replace").read() if os.path.isfile(A["gradle_log"]) else ""
    failed_tasks = re.findall(r"> Task (:\w+) FAILED", log_txt)
    lines.append(f"`./gradlew compileJava checkstyleMain checkstyleTest test` → código {rc}" + (f"; tarefas que falharam: {', '.join(failed_tasks)}" if failed_tasks else ""))
    errs = re.findall(r"^(/\S+?\.java):(\d+): error: (.*)$", log_txt, re.M)
    if errs:
        lines.append(f"Erros de compilação ({len(errs)}):")
        for path, ln, msg in errs[:40]:
            rel = os.path.relpath(path, WT) if path.startswith(WT) else path
            tag = " **[RDM]**" if rel in rdm_files else ""
            lines.append(f"- `{rel}:{ln}`{tag} {msg}")
        add("fail", "compile", f"{len(errs)} erro(s) de compilação")
    for kind in ("main", "test"):
        report = os.path.join(WT, "build", "reports", "checkstyle", f"{kind}.xml")
        if not os.path.isfile(report):
            continue
        try:
            root = ET.parse(report).getroot()
        except ET.ParseError:
            continue
        items = []
        for fe in root.iter("file"):
            for er in fe.iter("error"):
                rel = os.path.relpath(fe.get("name"), WT)
                items.append((rel, er.get("line"), er.get("message"), er.get("source", "").split(".")[-1]))
        if items:
            n_rdm = sum(1 for i in items if i[0] in rdm_files)
            lines.append(f"Checkstyle {kind}: {len(items)} violação(ões), {n_rdm} em arquivo RDM:")
            for rel, ln, msg, src in items[:40]:
                tag = " **[RDM]**" if rel in rdm_files else ""
                lines.append(f"- `{rel}:{ln}`{tag} {src}: {msg}")
            add("fail", f"checkstyle-{kind}", f"checkstyle{kind.capitalize()}: {len(items)} violação(ões) ({n_rdm} em arquivo RDM)")
        else:
            lines.append(f"Checkstyle {kind}: limpo.")
    total = fails = skipped = 0
    failures = []
    rdm_total = rdm_fail = 0
    for xmlf in glob.glob(os.path.join(WT, "build", "test-results", "test", "TEST-*.xml")):
        try:
            suite = ET.parse(xmlf).getroot()
        except ET.ParseError:
            continue
        cls = suite.get("name", "")
        t = int(suite.get("tests", 0)); f = int(suite.get("failures", 0)) + int(suite.get("errors", 0)); s = int(suite.get("skipped", 0))
        total += t; fails += f; skipped += s
        is_rdm = cls in rdm_test_classes
        if is_rdm:
            rdm_total += t; rdm_fail += f
        for tc in suite.iter("testcase"):
            bad = tc.find("failure") if tc.find("failure") is not None else tc.find("error")
            if bad is not None:
                msg = (bad.get("message") or "").splitlines()[0][:160] if bad.get("message") else ""
                failures.append((is_rdm, f"{cls}.{tc.get('name')}", msg))
    if total:
        lines.append(f"Testes: {total} executados, {fails} falha(s), {skipped} pulados. Testes RDM ({len(rdm_test_classes)} classes): {rdm_total} executados, {rdm_fail} falha(s).")
        for is_rdm, name, msg in sorted(failures, key=lambda x: not x[0])[:40]:
            lines.append(f"- {'**[RDM]** ' if is_rdm else ''}`{name}` {msg}")
        if rdm_fail:
            add("fail", "tests-rdm", f"{rdm_fail} falha(s) em testes RDM")
        if fails - rdm_fail:
            add("fail", "tests-upstream", f"{fails - rdm_fail} falha(s) em testes do upstream (com o código RDM junto)")
    elif not errs:
        lines.append("Nenhum resultado de teste encontrado.")
    if rc != 0 and not any(x[0] == "fail" for x in findings if x[1] in ("compile", "checkstyle-main", "checkstyle-test", "tests-rdm", "tests-upstream")):
        tail = "\n".join(log_txt.splitlines()[-25:])
        lines += ["Gradle terminou com erro sem falha identificada; fim do log:", "```", tail, "```"]
        add("fail", "build", f"gradle terminou com código {rc}")
    lines.append(f"Log completo: `{A['gradle_log_out']}`")
section("Build e testes", lines)

# ── resumo ───────────────────────────────────────────────────────────────────
for fnd in findings:
    # ACCEPT rebaixa atenção; de quebra, só changeSet editado in place (já compensado), preso ao conteúdo
    if fnd[1] in accepts and (fnd[0] == "warn" or fnd[1].startswith("schema-inplace:")):
        fnd[0] = "accepted"
        fnd[2] += f" (aceito no manifesto: {accepts[fnd[1]]})"
worst = max([LEVELS.get(f[0], 0) for f in findings] or [0])
status = {0: "OK", 1: "ATENÇÃO", 2: "QUEBRA"}[worst]
out = [f"# Verificador de sync do fork RDM — {status}", "",
       f"Gerado em {datetime.now().strftime('%Y-%m-%d %H:%M')} por `scripts/rdm-sync-check.sh`. "
       f"Código de saída **{worst}** (0 ok, 1 atenção, 2 quebra).", ""]
out.append("## Resumo")
out.append("")
if findings:
    order = {"fail": 0, "warn": 1, "accepted": 2, "info": 3}
    for lvl, cid, title in sorted(findings, key=lambda x: order.get(x[0], 9)):
        out.append(f"- [{LABEL[lvl]}] `{cid}` — {title}")
else:
    out.append("- Nada a apontar: merge limpo, âncoras presentes, build e testes verdes.")
out.append("")
for title, ls in sections:
    out.append(f"## {title}")
    out.append("")
    out += ls
    out.append("")
out.append("## Checklist do sync")
out.append("")
out += [
    "- [ ] Cada QUEBRA resolvida e cada ATENÇÃO explicada no registro do sync (`traccar-fork-sync.md`).",
    "- [ ] changeSet editado in place → `changelog-rdm-*.xml` compensatório (com precondition) no fim do changelog-master.",
    "- [ ] Changelogs novos descritos para o `rdm-traccar-ops` (tempo de ALTER, conversões de dado).",
    "- [ ] Chaves novas/alteradas conferidas contra o traccar.xml/env de dev e prod.",
    "- [ ] Mirror `Mateuus/traccar-web` contém o ponteiro do submódulo (senão o Dockerfile.rdm não builda).",
    "- [ ] Manifesto `RDM-CUSTOMIZATIONS.md` atualizado se algum gancho mudou de lugar ou de forma.",
]
open(A["out"], "w", encoding="utf-8").write("\n".join(out) + "\n")
print("\n".join(out[:out.index("## Resumo") + 2 + max(1, len(findings))]))
sys.exit(worst)
PYEOF

# ── traccar-web: cache bare parcial para consultar o mirror e o upstream do web ──
WEB_STATUS=ok
WEB_CACHE="$CACHE_DIR/traccar-web.git"
if [ "$DO_FETCH" = 1 ]; then
    mkdir -p "$CACHE_DIR"
    if [ ! -d "$WEB_CACHE" ]; then git init --bare --quiet "$WEB_CACHE" || WEB_STATUS="init falhou"; fi
    if [ "$WEB_STATUS" = ok ]; then
        git -C "$WEB_CACHE" remote add mirror "$MIRROR_URL" 2>/dev/null || git -C "$WEB_CACHE" remote set-url mirror "$MIRROR_URL"
        git -C "$WEB_CACHE" remote add webup "$WEB_UPSTREAM_URL" 2>/dev/null || git -C "$WEB_CACHE" remote set-url webup "$WEB_UPSTREAM_URL"
        log "consultando traccar-web (mirror e upstream, sem blobs)"
        timeout 180 git -C "$WEB_CACHE" fetch --quiet --filter=blob:none mirror "+refs/heads/master:refs/mirror/master" 2>/dev/null || WEB_STATUS="fetch do mirror falhou"
        timeout 180 git -C "$WEB_CACHE" fetch --quiet --filter=blob:none webup "+refs/heads/master:refs/webup/master" 2>/dev/null || WEB_STATUS="fetch do traccar/traccar-web falhou"
    fi
elif [ -d "$WEB_CACHE" ]; then
    WEB_STATUS=ok
else
    WEB_STATUS="--no-fetch e sem cache"
fi

ARGS=$(python3 -c 'import json,sys; k=sys.argv[1::2]; v=sys.argv[2::2]; print(json.dumps(dict(zip(k,v))))' \
    repo "$REPO" wt "$WT" manifest "$MANIFEST" before "$BEFORE_SHA" target "$TARGET_SHA" since "$SINCE_SHA" \
    head "$HEAD_SHA" base "$BASE_SHA" branch "$BRANCH" target_ref "$TARGET" since_ref "$SINCE" fetch "$FETCH_STATUS" \
    wip_count "$WIP_COUNT" wip_included "$WIP_INCLUDED" merge_state "$MERGE_STATE" conflicts "$CONFLICTS" \
    build_state "$BUILD_STATE" gradle_rc "$GRADLE_RC" gradle_log "$GRADLE_LOG" gradle_log_out "${OUT%.md}.gradle.log" \
    web_status "$WEB_STATUS" web_cache "$WEB_CACHE" out "$OUT")

python3 -I "$HELPER" "$ARGS"
RC=$?
[ "$RC" -le 2 ] || RC=3
echo "" >&2
log "relatório: $OUT"
exit "$RC"
