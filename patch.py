#!/usr/bin/env python3
import base64, os, re, shutil, sys
from pathlib import Path

ROOT = Path(sys.argv[1])
N, PKG, NOME = 30, "com.dreygram.messenger", "DreyGram"
ABI = "arm64-v8a"
M = ROOT / "TMessagesProj"
APP = ROOT / "TMessagesProj_App"
JAVA = M / "src/main/java/org/telegram/messenger"
UI = M / "src/main/java/org/telegram/ui"
NET = M / "jni/tgnet"


def read(path):
    return path.read_text(encoding="utf-8")


def write(path, text):
    path.write_text(text, encoding="utf-8")


def sub(path, pattern, repl, required=True):
    text, n = re.subn(pattern, repl, read(path))
    if required and not n:
        sys.exit(f"ERRO: padrao nao encontrado em {path.name}: {pattern}")
    write(path, text)


def keep(value):
    return lambda m: m[1] + value


def aviso(msg):
    print(f"AVISO: {msg}")


def match_brace(src, open_idx):
    """open_idx aponta para '{'; devolve o indice do '}' correspondente
    (ignora strings, chars e comentarios)."""
    depth, i, n = 0, open_idx, len(src)
    while i < n:
        c = src[i]
        if c == '"':
            i += 1
            while src[i] != '"':
                i += 2 if src[i] == "\\" else 1
            i += 1
            continue
        if c == "'":
            i += 1
            while src[i] != "'":
                i += 2 if src[i] == "\\" else 1
            i += 1
            continue
        if src.startswith("//", i):
            i = src.index("\n", i)
            continue
        if src.startswith("/*", i):
            i = src.index("*/", i + 2) + 2
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    sys.exit("ERRO: chave sem fechamento")


def find_method(src, signature, must_contain):
    """Primeiro metodo cujo corpo contem `must_contain`. Devolve (match, corpo)."""
    for m in re.finditer(signature, src):
        end = match_brace(src, m.end() - 1)
        body = src[m.end() - 1:end + 1]
        if re.search(must_contain, body):
            return m, body
    return None, None


env = os.environ
for k in ("APP_ID", "APP_HASH", "KEYSTORE_B64", "KEYSTORE_PASS"):
    if not env.get(k):
        sys.exit(f"ERRO: falta o secret {k}")

# ---------------------------------------------------------------- 30 contas
uc = JAVA / "UserConfig.java"
sub(uc, r"(MAX_ACCOUNT_(?:DEFAULT_)?COUNT\s*=\s*)\d+", keep(str(N)))
sub(uc, r"(int getMaxAccountCount\(\)\s*\{)[^}]*\}", keep("\n        return MAX_ACCOUNT_COUNT;\n    }"))
sub(NET / "Defines.h", r"(#define\s+MAX_ACCOUNT_COUNT\s+)\d+", keep(str(N)))

cm = NET / "ConnectionsManager.cpp"
src = read(cm)
m = re.search(r"ConnectionsManager\s*&\s*ConnectionsManager::getInstance\s*\([^)]*\)\s*\{", src)
if not m:
    sys.exit("ERRO: getInstance nao encontrado")
depth, i = 1, m.end()
while depth:
    depth += {"{": 1, "}": -1}.get(src[i], 0)
    i += 1
novo = """ConnectionsManager& ConnectionsManager::getInstance(int32_t instanceNum) {
    static ConnectionsManager *instances[MAX_ACCOUNT_COUNT] = {};
    static std::mutex mutex;
    std::lock_guard<std::mutex> lock(mutex);
    if (!instances[instanceNum]) instances[instanceNum] = new ConnectionsManager(instanceNum);
    return *instances[instanceNum];
}"""
cm.write_text("#include <mutex>\n" + src[:m.start()] + novo + src[i:], encoding="utf-8")

# ------------------------------------------- Quote Forward (forwardFromMyName)
# Metodo principal de encaminhamento: forwardFromMyName sempre true.
sub(JAVA / "SendMessagesHelper.java",
    r"(\bsendMessage\s*\(\s*(?:final\s+)?ArrayList<MessageObject>[^)]*?\bboolean\s+)forwardFromMyName\b([^)]*\)\s*\{)",
    lambda m: m[1] + "forwardOriginal" + m[2] + "\n        boolean forwardFromMyName = true;")

# ------------------------------------------------------------- Nome e pacote
for f in (M / "src/main/res").glob("values*/strings.xml"):
    sub(f, r'(<string name="AppName(?:Beta)?">)[^<]*', keep(NOME), required=f.parent.name == "values")
gp = ROOT / "gradle.properties"
sub(gp, r"(?m)^(APP_PACKAGE=).*$", keep(PKG))
own = Path(__file__).with_name("google-services.json")
for f in ROOT.rglob("google-services.json"):
    if own.exists():
        shutil.copy(own, f)
    else:
        sub(f, r'("package_name"\s*:\s*")org\.telegram\.messenger', keep(PKG), required=False)

# ------------------------------------------------ Suas credenciais e assinatura
bv = JAVA / "BuildVars.java"
sub(bv, r"(\bAPP_ID\s*=\s*)\d+", keep(env["APP_ID"].strip()))
sub(bv, r'(\bAPP_HASH\s*=\s*)"[^"]*"', keep('"' + env["APP_HASH"].strip() + '"'))
(M / "config/release.keystore").write_bytes(base64.b64decode(env["KEYSTORE_B64"]))
for k, v in (("RELEASE_KEY_ALIAS", "dreygram"), ("RELEASE_KEY_PASSWORD", env["KEYSTORE_PASS"]),
             ("RELEASE_STORE_PASSWORD", env["KEYSTORE_PASS"])):
    sub(gp, rf"(?m)^({k}=).*$", keep(v))

# ------------------------------------------------- ID em todos os perfis
# Uma linha "ID" (toque para copiar) abaixo da bio ou do nome de usuario, em qualquer perfil:
# usuarios, bots, grupos, supergrupos, canais e o proprio perfil.
pa = UI / "ProfileActivity.java"
t = read(pa)

for campo in ("userId", "chatId"):
    if not re.search(rf"\bprivate\s+(?:final\s+)?(?:long|int)\s+{campo}\b", t):
        sys.exit(f"ERRO: campo {campo} nao encontrado em ProfileActivity")

# 1) campo da linha
m = re.search(r"\n[ \t]*private\s+int\s+rowCount\s*;[^\n]*", t)
if not m:
    sys.exit("ERRO: 'private int rowCount;' nao encontrado em ProfileActivity")
t = t[:m.end()] + "\n    private int dreyIdRow = -1;" + t[m.end():]

# 2) metodos auxiliares + posicao da linha (primeira linha da lista)
helpers = '''
    // ---- DreyGram: ID em todos os perfis ----
    private String dreyIdValue() {
        try {
            if (chatId != 0) {
                TLRPC.Chat dreyChat = getMessagesController().getChat(chatId);
                if (dreyChat != null && org.telegram.messenger.ChatObject.isChannel(dreyChat)) {
                    return "-100" + chatId;
                }
                return "-" + chatId;
            }
            if (userId != 0) {
                return String.valueOf(userId);
            }
        } catch (Throwable ignore) {
        }
        return "";
    }

    private String dreyIdLabel() {
        try {
            if (chatId != 0) {
                TLRPC.Chat dreyChat = getMessagesController().getChat(chatId);
                if (dreyChat != null && org.telegram.messenger.ChatObject.isChannel(dreyChat)) {
                    return (dreyChat.megagroup ? "ID do supergrupo" : "ID do canal") + " (interno " + chatId + ") \\u2022 toque para copiar";
                }
                return "ID do grupo (interno " + chatId + ") \\u2022 toque para copiar";
            }
            if (userId != 0) {
                TLRPC.User dreyUser = getMessagesController().getUser(userId);
                if (dreyUser != null && dreyUser.bot) {
                    return "ID do bot \\u2022 toque para copiar";
                }
                return "ID do usu\\u00e1rio \\u2022 toque para copiar";
            }
        } catch (Throwable ignore) {
        }
        return "ID";
    }

    // poe o ID logo abaixo da bio / nome de usuario, empurrando as linhas seguintes
    private void dreyPlaceIdRow() {
        dreyIdRow = -1;
        if (userId == 0 && chatId == 0) {
            return;
        }
        try {
            java.util.ArrayList<java.lang.reflect.Field> rows = new java.util.ArrayList<>();
            int anchor = -1, phone = -1;
            for (java.lang.reflect.Field f : ProfileActivity.class.getDeclaredFields()) {
                String n = f.getName();
                if (f.getType() != int.class || n.equals("dreyIdRow") || !n.matches(".*Row\\\\d?")
                        || java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                f.setAccessible(true);
                rows.add(f);
                if (n.equals("usernameRow") || n.equals("bioRow") || n.equals("userInfoRow") || n.equals("channelInfoRow")) {
                    anchor = Math.max(anchor, f.getInt(this));
                } else if (n.equals("phoneRow")) {
                    phone = f.getInt(this);
                }
            }
            int at = (anchor >= 0 ? anchor : phone) + 1;
            for (java.lang.reflect.Field f : rows) {
                int v = f.getInt(this);
                if (v >= at) {
                    f.setInt(this, v + 1);
                }
            }
            dreyIdRow = at;
            rowCount++;
        } catch (Throwable e) {
            dreyIdRow = rowCount++;
        }
    }

    private void dreyCopyId() {
        String dreyId = dreyIdValue();
        if (dreyId.length() == 0) {
            return;
        }
        org.telegram.messenger.AndroidUtilities.addToClipboard(dreyId);
        if (getParentActivity() != null) {
            android.widget.Toast.makeText(getParentActivity(), "ID copiado: " + dreyId, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

'''
m = re.search(r"\n([ \t]*)(?:private|public|protected)?[ \t]*void\s+updateRowsIds\s*\(\s*\)\s*\{", t)
if not m:
    sys.exit("ERRO: updateRowsIds() nao encontrado em ProfileActivity")
novo = m.group(0) + "\n        dreyBaseRows();\n        dreyPlaceIdRow();\n    }\n"
antigo = m.group(0).replace("updateRowsIds", "dreyBaseRows")
t = t[:m.start()] + "\n" + helpers.rstrip("\n") + "\n" + novo + antigo + t[m.end():]

# 3) tipo da linha (mesmo tipo da linha de telefone/username = TextDetailCell)
m, body = find_method(t, r"public\s+int\s+getItemViewType\s*\(\s*(?:final\s+)?int\s+(\w+)\s*\)\s*\{", r"\b(?:usernameRow|phoneRow)\b")
if not m:
    sys.exit("ERRO: getItemViewType (ListAdapter) nao encontrado em ProfileActivity")
posvar = m.group(1)
tipo = re.search(rf"\b{posvar}\s*==\s*(?:phoneRow|usernameRow)\b[^{{}};]*\{{\s*return\s+([\w.]+)\s*;", body)
if not tipo:
    sys.exit("ERRO: tipo da linha de telefone/username nao identificado em getItemViewType")
t = t[:m.end()] + f"\n            if ({posvar} == dreyIdRow) {{\n                return {tipo.group(1)};\n            }}" + t[m.end():]

# 4) conteudo da linha
m, body = find_method(
    t, r"public\s+void\s+onBindViewHolder\s*\(\s*(?:final\s+)?(?:RecyclerView\.)?ViewHolder\s+(\w+)\s*,\s*(?:final\s+)?int\s+(\w+)\s*\)\s*\{",
    r"\b(?:usernameRow|phoneRow)\b")
if not m:
    sys.exit("ERRO: onBindViewHolder (ListAdapter) nao encontrado em ProfileActivity")
hv, pv = m.group(1), m.group(2)
bind = (f"\n            if ({pv} == dreyIdRow && {hv}.itemView instanceof org.telegram.ui.Cells.TextDetailCell) {{"
        f"\n                ((org.telegram.ui.Cells.TextDetailCell) {hv}.itemView).setTextAndValue(dreyIdValue(), dreyIdLabel(), true);"
        f"\n                return;\n            }}")
t = t[:m.end()] + bind + t[m.end():]

# 5) toque = copiar o ID
click = (r"listView\.setOnItemClickListener\(\s*(?:"
         r"\(?\s*\w+\s*,\s*(\w+)\s*(?:,\s*\w+\s*,\s*\w+\s*)?\)?\s*->\s*\{"
         r"|new\s+[\w.]+\s*\(\s*\)\s*\{\s*(?:@Override\s*)?public\s+void\s+onItemClick\s*\([^)]*?int\s+(\w+)[^)]*\)\s*\{)")
m = re.search(click, t)
if m:
    pv = m.group(1) or m.group(2)
    t = t[:m.end()] + f"\n            if ({pv} == dreyIdRow) {{\n                dreyCopyId();\n                return;\n            }}" + t[m.end():]
else:
    aviso("clique da lista do perfil nao encontrado: o ID aparece, mas sem copiar ao tocar")

# 6) animacao de diff da lista (opcional)
m = re.search(r"(?m)^([ \t]*)put\(\+\+pointer,\s*\w+\s*,\s*(\w+)\s*\)\s*;", t)
if m:
    t = t[:m.start()] + f"{m.group(1)}put(++pointer, dreyIdRow, {m.group(2)});\n" + t[m.start():]
else:
    aviso("DiffCallback.put nao encontrado (so afeta a animacao da lista)")
write(pa, t)
print("DreyGram: ID nos perfis aplicado")

# --------------------------------------------- Test Backend na tela de login
la = UI / "LoginActivity.java"
t = read(la)

# caixa "Test Backend": forca TODAS as condicoes "if" em volta da criacao dela
DBG = r"BuildVars\.DEBUG_(?:PRIVATE_)?VERSION\b"


def condicoes(src, pos):
    """Intervalos das condicoes dos 'if' que envolvem pos (do mais interno ao externo)."""
    limpo = re.sub(r'"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'|//[^\n]*|/\*.*?\*/',
                   lambda m: " " * len(m[0]), src, flags=re.S)
    pilha = []
    for i, c in enumerate(limpo[:pos]):
        if c == "{":
            pilha.append(i)
        elif c == "}" and pilha:
            pilha.pop()
    for abre in reversed(pilha):
        fecha = len(limpo[:abre].rstrip()) - 1
        if fecha < 0 or limpo[fecha] != ")":
            continue
        nivel, i = 0, fecha
        while i >= 0:
            nivel += {")": 1, "(": -1}.get(limpo[i], 0)
            if not nivel:
                break
            i -= 1
        if re.search(r"\bif\s*$", limpo[:i]):
            yield i + 1, fecha


m = re.search(r"testBackendCheckBox\s*=\s*new\s+CheckBoxCell", t)
if not m:
    sys.exit("ERRO: caixa 'Test Backend' nao encontrada em LoginActivity")
linha = t[:m.start()].count("\n")
print("---- DreyGram: codigo original em volta da caixa Test Backend ----")
print("\n".join(t.split("\n")[max(0, linha - 12):linha + 8]))
print("------------------------------------------------------------------")
achadas = list(condicoes(t, m.start()))
for a, b in achadas:
    print(f"DreyGram: condicao forcada para true: if ({t[a:b]})")
    t = t[:a] + "true" + t[b:]
n_box = len(achadas)

# garante visivel mesmo que o original esconda a caixa
t = re.sub(r"\n([ \t]*)addView\(\s*testBackendCheckBox\b[^;]*;",
           lambda m: m[0] + f"\n{m[1]}testBackendCheckBox.setVisibility(android.view.View.VISIBLE);", t)

# variaveis do tipo allowTestBackend / isTestBackend presas ao modo debug
t, n_cmp = re.subn(r"(boolean\s+\w*[Tt]est\w*\s*=\s*)" + DBG, lambda m: m[1] + "true", t)

# troca de backend tambem nao pode depender do modo debug
pos = [m.start() for m in re.finditer(r"\bswitchBackend\s*\(", t)]
for p_ in reversed(pos):
    for a, b in list(condicoes(t, p_)):
        novo = re.sub(DBG, "true", t[a:b])
        t = t[:a] + novo + t[b:]

# numeros de teste (+999 ...) nao podem cair em "pais invalido" fora do modo debug
t, n_999 = re.subn(
    r"(countryState\s*==\s*2\s*&&\s*!BuildVars\.DEBUG_VERSION)(\s*\))",
    lambda m: m[1] + ' && !"999".equals(codeField.getText().toString())' + m[2], t)
write(la, t)
print(f"DreyGram: Test Backend (caixa={n_box}, comparacao={n_cmp}, codigo 999={n_999})")
if not n_cmp:
    aviso("trava na comparacao do backend nao encontrada (ok se ja estiver sem trava)")
if not n_999:
    aviso("validacao do codigo 999 nao encontrada (numeros de teste podem dar 'pais invalido')")

# ------------------------------------------- Logo roxa + tema roxo padrao
# (logo/ e visual.py ficam ao lado deste patch.py)
sys.path.insert(0, str(Path(__file__).resolve().parent))
from visual import aplicar as aplicar_visual
aplicar_visual(ROOT, Path(__file__).resolve().parent)

# ------------- Drawer completo (perfil, contas, menu, puxar da borda esquerda)
shutil.copy(Path(__file__).resolve().parent / "DreyDrawer.java", UI / "DreyDrawer.java")
sub(UI / "DialogsActivity.java", r"(?m)^(    public void onResume\(\)\s*\{)",
    keep("\n        org.telegram.ui.DreyDrawer.attach(this, actionBar);"))
if "Proxy.newProxyInstance" not in read(UI / "DreyDrawer.java"):
    sys.exit("ERRO: DreyDrawer.java copiado nao e a versao completa (gesto de puxar ausente)")
print("DreyGram: drawer completo aplicado (menu, contas, tema sol/lua, puxar da borda)")

# ---------------------------------- Somente ARM64 + sem R8/minify/shrink
HOOK_APP = f'''

// ===== DreyGram: somente {ABI}, sem R8/minify/shrink =====
android {{
    defaultConfig {{
        try {{ ndk {{ abiFilters.clear(); abiFilters.add("{ABI}") }} }} catch (Throwable ignored) {{ }}
    }}
    try {{
        productFlavors.configureEach {{ flavor ->
            try {{ flavor.ndk.abiFilters.clear(); flavor.ndk.abiFilters.add("{ABI}") }} catch (Throwable ignored) {{ }}
        }}
    }} catch (Throwable ignored) {{ }}
    try {{
        buildTypes.configureEach {{ bt ->
            try {{ bt.minifyEnabled = false }} catch (Throwable ignored) {{ }}
            try {{ bt.shrinkResources = false }} catch (Throwable ignored) {{ }}
        }}
    }} catch (Throwable ignored) {{ }}
}}
'''
HOOK_LIB = f'''

// ===== DreyGram: somente {ABI}, sem R8/minify/shrink =====
android {{
    defaultConfig {{
        try {{ ndk {{ abiFilters.clear(); abiFilters.add("{ABI}") }} }} catch (Throwable ignored) {{ }}
        try {{ externalNativeBuild {{ cmake {{ abiFilters.clear(); abiFilters.add("{ABI}") }} }} }} catch (Throwable ignored) {{ }}
        try {{ externalNativeBuild {{ ndkBuild {{ abiFilters.clear(); abiFilters.add("{ABI}") }} }} }} catch (Throwable ignored) {{ }}
    }}
    try {{
        buildTypes.configureEach {{ bt ->
            try {{ bt.minifyEnabled = false }} catch (Throwable ignored) {{ }}
            try {{ bt.shrinkResources = false }} catch (Throwable ignored) {{ }}
        }}
    }} catch (Throwable ignored) {{ }}
}}
'''

alvos = [(APP / "build.gradle", HOOK_APP), (M / "build.gradle", HOOK_LIB)]
if not alvos[0][0].exists():
    sys.exit("ERRO: TMessagesProj_App/build.gradle nao encontrado")
for g, hook in alvos:
    if not g.exists():
        continue
    t = read(g)
    t, n_abi = re.subn(r"(abiFilters[ \t]+)(?:[\"'][\w\-]+[\"'][ \t]*,?[ \t]*)+", rf'\1"{ABI}" ', t)
    t, n_min = re.subn(r"\b((?:is)?[mM]inifyEnabled(?:\s*=\s*|\s+))true\b", r"\1false", t)
    t, n_shr = re.subn(r"\b((?:is)?[sS]hrinkResources(?:\s*=\s*|\s+))true\b", r"\1false", t)
    write(g, t.rstrip("\n") + hook)
    print(f"DreyGram: {g.parent.name}/build.gradle -> abiFilters={n_abi}, minify off={n_min}, shrink off={n_shr}")
    if re.search(r"\b(?:is)?[mM]inifyEnabled(?:\s*=\s*|\s+)true\b", t):
        sys.exit(f"ERRO: minifyEnabled ainda ligado em {g}")
print("DreyGram: patch aplicado")
