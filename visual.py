#!/usr/bin/env python3
"""DreyGram: logo roxa + tema roxo (💜) como padrao. Chamado pelo patch.py.

Interruptores (mude para False para pular uma parte se o build der problema):
"""
import colorsys
import re
import sys
from pathlib import Path

LOGO_ROXA = True
TEMA_ROXO = True

ROXO = "#FFB441FC"  # cor da logo

DENS = r"(ldpi|mdpi|tvdpi|xxxhdpi|xxhdpi|xhdpi|hdpi)"

ADAPTIVE_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/dreygram_icon_bg" />
    <foreground android:drawable="@drawable/dreygram_icon_fg" />
    <monochrome android:drawable="@drawable/dreygram_icon_fg" />
</adaptive-icon>
"""

COLORS_XML = f"""<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="dreygram_icon_bg">{ROXO}</color>
</resources>
"""

# ---- Tema ROXO ESCURO ------------------------------------------------------
# O .attheme e gerado no build a partir do tema escuro REAL do Telegram (darkblue.attheme):
# todas as cores azuis/ciano viram roxo (rotacao de matiz) e depois as cores principais
# recebem a paleta da logo. Assim nenhuma chave fica faltando (tema escuro parcial = texto ilegivel).
BASES = ("darkblue.attheme", "night.attheme")

# matiz entre H_MIN e H_MAX (graus) e comprimido na faixa roxa [R_MIN, R_MAX]
H_MIN, H_MAX = 170.0, 265.0
R_MIN, R_MAX = 255.0, 300.0

OVERRIDES = {
    # superficies (parecidas com o fundo da logo, #15131A)
    "windowBackgroundWhite": "#FF15131A",
    "windowBackgroundGray": "#FF0F0D14",
    "actionBarDefault": "#FF1E1829",
    "actionBarDefaultIcon": "#FFFFFFFF",
    "actionBarDefaultTitle": "#FFFFFFFF",
    "actionBarDefaultSelector": "#33FFFFFF",
    "avatar_backgroundActionBar": "#FF1E1829",
    "avatar_backgroundActionBarBlue": "#FF1E1829",
    "chat_wallpaper": "#FF120F18",
    "chat_inBubble": "#FF241D32",
    "chat_inBubbleSelected": "#FF2E2542",
    "chat_outBubble": "#FF6D28D9",
    "chat_outBubbleSelected": "#FF5B21B6",
    "chat_messageTextOut": "#FFFFFFFF",
    "chat_outTimeText": "#FFE9D5FF",
    "chat_outSentCheck": "#FFE9D5FF",
    "chat_outSentCheckRead": "#FFFFFFFF",
    # destaques (cor da logo e tons claros para texto em fundo escuro)
    "chats_actionBackground": "#FFB441FC",
    "chats_actionPressedBackground": "#FF9A2FE0",
    "chats_actionIcon": "#FFFFFFFF",
    "chats_unreadCounter": "#FFB441FC",
    "chats_unreadCounterText": "#FFFFFFFF",
    "chats_sentCheck": "#FFC084FC",
    "chats_sentReadCheck": "#FFC084FC",
    "chats_verifiedBackground": "#FFB441FC",
    "chat_messagePanelSend": "#FFB441FC",
    "chat_messagePanelVoiceBackground": "#FFB441FC",
    "chat_messagePanelCursor": "#FFC084FC",
    "windowBackgroundWhiteBlueHeader": "#FFC084FC",
    "windowBackgroundWhiteBlueText": "#FFC084FC",
    "windowBackgroundWhiteBlueText2": "#FFC084FC",
    "windowBackgroundWhiteBlueText3": "#FFC084FC",
    "windowBackgroundWhiteBlueText4": "#FFC084FC",
    "windowBackgroundWhiteBlueText5": "#FFC084FC",
    "windowBackgroundWhiteBlueText6": "#FFC084FC",
    "windowBackgroundWhiteBlueText7": "#FFC084FC",
    "windowBackgroundWhiteBlueIcon": "#FFB441FC",
    "windowBackgroundWhiteBlueButton": "#FFB441FC",
    "windowBackgroundWhiteLinkText": "#FFC084FC",
    "windowBackgroundWhiteLinkSelection": "#33C084FC",
    "chat_messageLinkIn": "#FFC084FC",
    "chat_messageLinkOut": "#FFF3E8FF",
    "switchTrackBlueChecked": "#FFB441FC",
    "switchTrackBlueThumbChecked": "#FFFFFFFF",
    "checkbox": "#FFB441FC",
    "checkboxCheck": "#FFFFFFFF",
    "radioBackgroundChecked": "#FFB441FC",
    "dialogTextBlue": "#FFC084FC",
    "dialogTextBlue2": "#FFC084FC",
    "dialogTextBlue3": "#FFC084FC",
    "dialogTextBlue4": "#FFC084FC",
    "dialogButton": "#FFC084FC",
    "dialogLineProgress": "#FFB441FC",
    "dialogCheckboxSquareBackground": "#FFB441FC",
    "dialogRadioBackgroundChecked": "#FFB441FC",
    "progressCircle": "#FFB441FC",
    "fastScrollActive": "#FFB441FC",
    "featuredStickers_addButton": "#FFB441FC",
    "chat_inReplyLine": "#FFB441FC",
    "chat_inReplyNameText": "#FFC084FC",
    "chat_outReplyLine": "#FFE9D5FF",
    "chat_outReplyNameText": "#FFFFFFFF",
}

THEME_BLOCK = """
__I__// ---- DreyGram: tema roxo escuro (\\uD83D\\uDC9C) como padrao ----
__I__ThemeInfo dreyThemeInfo = new ThemeInfo();
__I__dreyThemeInfo.name = "DreyGram \\uD83D\\uDC9C";
__I__dreyThemeInfo.assetName = "dreygram.attheme";
__I__dreyThemeInfo.previewBackgroundColor = 0xff15131a;
__I__dreyThemeInfo.previewInColor = 0xff241d32;
__I__dreyThemeInfo.previewOutColor = 0xff6d28d9;
__I__dreyThemeInfo.sortIndex = 0;
__I__try {
__I__    java.lang.reflect.Field dreyDark = ThemeInfo.class.getDeclaredField("isDark");
__I__    dreyDark.setAccessible(true);
__I__    dreyDark.setInt(dreyThemeInfo, 1);
__I__} catch (Throwable dreyIgnore) {
__I__}
__I__themes.add(dreyThemeInfo);
__I__themesDict.put(dreyThemeInfo.name, dreyThemeInfo);
__I__defaultTheme = currentTheme = currentDayTheme = dreyThemeInfo;
"""


def _cor_para_int(valor):
    """'-14472899' ou '#AARRGGBB' / '#RRGGBB' -> int ARGB sem sinal; None se nao for cor."""
    valor = valor.strip()
    if re.fullmatch(r"-?\d+", valor):
        return int(valor) & 0xFFFFFFFF
    m = re.fullmatch(r"#([0-9a-fA-F]{8}|[0-9a-fA-F]{6})", valor)
    if m:
        h = m.group(1)
        return int(h if len(h) == 8 else "FF" + h, 16)
    return None


def _int_para_texto(argb):
    """int ARGB -> inteiro com sinal (formato do .attheme)."""
    return str(argb - (1 << 32) if argb >= (1 << 31) else argb)


def _azul_para_roxo(argb):
    a = (argb >> 24) & 0xFF
    r, g, b = (argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF
    h, sat, v = colorsys.rgb_to_hsv(r / 255.0, g / 255.0, b / 255.0)
    graus = h * 360.0
    if sat >= 0.08 and H_MIN <= graus <= H_MAX:
        graus = R_MIN + (graus - H_MIN) * (R_MAX - R_MIN) / (H_MAX - H_MIN)
        r2, g2, b2 = colorsys.hsv_to_rgb(graus / 360.0, sat, v)
        r, g, b = int(round(r2 * 255)), int(round(g2 * 255)), int(round(b2 * 255))
    return (a << 24) | (r << 16) | (g << 8) | b


def gerar_attheme(base_bytes):
    """Tema escuro azul do Telegram -> tema escuro roxo (bytes)."""
    cabeca, sep, cauda = base_bytes.partition(b"WPS\n")  # imagem de papel de parede, se houver
    linhas = cabeca.decode("latin-1").splitlines()
    vistos, saida = set(), []
    for linha in linhas:
        if "=" not in linha or linha.lstrip().startswith("#"):
            saida.append(linha)
            continue
        chave, valor = linha.split("=", 1)
        chave = chave.strip()
        if chave in OVERRIDES:
            saida.append(f"{chave}={_int_para_texto(_cor_para_int(OVERRIDES[chave]))}")
            vistos.add(chave)
            continue
        cor = _cor_para_int(valor)
        if cor is None:  # ex.: WLS=link do papel de parede
            saida.append(linha)
        else:
            saida.append(f"{chave}={_int_para_texto(_azul_para_roxo(cor))}")
    for chave, hexa in OVERRIDES.items():
        if chave not in vistos:
            saida.append(f"{chave}={_int_para_texto(_cor_para_int(hexa))}")
    texto = "\n".join(saida) + "\n"
    return texto.encode("latin-1") + sep + cauda


def _achar_base(assets):
    for nome in BASES:
        if (assets / nome).exists():
            return assets / nome
    for f in sorted(assets.glob("*.attheme")):
        if re.search(r"dark|night", f.name, re.I):
            return f
    return None


def _res_icon_files(root):
    """Todos os ic_launcher / ic_launcher_round em res/mipmap*."""
    achados = []
    for f in root.rglob("ic_launcher*"):
        if "/build/" in f.as_posix() or not f.is_file():
            continue
        if f.stem not in ("ic_launcher", "ic_launcher_round"):
            continue
        if f.suffix not in (".png", ".webp", ".xml"):
            continue
        if f.parent.parent.name != "res" or not f.parent.name.startswith("mipmap"):
            continue
        achados.append(f)
    return achados


def aplicar_logo(root, here):
    logo = here / "logo"
    fg = logo / "adaptive_foreground.png"
    if not fg.exists():
        sys.exit("ERRO: pasta logo/ nao encontrada ao lado do patch.py")

    arquivos = _res_icon_files(root)
    if not arquivos:
        sys.exit("ERRO: nenhum ic_launcher encontrado em res/mipmap* (estrutura do Telegram mudou?)")

    n_png = n_xml = 0
    resdirs = set()
    for f in arquivos:
        resdirs.add(f.parent.parent)
        if f.suffix == ".xml":
            f.write_text(ADAPTIVE_XML, encoding="utf-8")
            n_xml += 1
            continue
        m = re.search(DENS, f.parent.name)
        dens = m.group(1) if m else "xxhdpi"
        src = logo / f"mipmap-{dens}" / "ic_launcher.png"
        f.unlink()  # evita .png + .webp duplicados
        f.with_suffix(".png").write_bytes(src.read_bytes())
        n_png += 1

    for res in resdirs:
        (res / "drawable-nodpi").mkdir(parents=True, exist_ok=True)
        (res / "drawable-nodpi" / "dreygram_icon_fg.png").write_bytes(fg.read_bytes())
        (res / "values").mkdir(parents=True, exist_ok=True)
        (res / "values" / "dreygram_icon.xml").write_text(COLORS_XML, encoding="utf-8")
        # garante o icone adaptativo (API 26+) mesmo que o original nao tivesse
        v26 = res / "mipmap-anydpi-v26"
        v26.mkdir(parents=True, exist_ok=True)
        for nome in ("ic_launcher.xml", "ic_launcher_round.xml"):
            (v26 / nome).write_text(ADAPTIVE_XML, encoding="utf-8")

    if not n_png:
        sys.exit("ERRO: nenhum ic_launcher .png/.webp substituido")
    print(f"DreyGram: logo roxa aplicada (png/webp={n_png}, xml adaptativo={n_xml}, modulos={len(resdirs)})")


def aplicar_tema(root):
    assets = root / "TMessagesProj/src/main/assets"
    base = _achar_base(assets) if assets.exists() else None
    if base is None:
        sys.exit("ERRO: tema escuro base (darkblue.attheme) nao encontrado em TMessagesProj/src/main/assets. "
                 "Ponha TEMA_ROXO = False em visual.py para gerar so com a logo.")
    (assets / "dreygram.attheme").write_bytes(gerar_attheme(base.read_bytes()))

    theme = root / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java"
    if not theme.exists():
        sys.exit("ERRO: Theme.java nao encontrado")
    t = theme.read_text(encoding="utf-8")
    if "dreyThemeInfo" in t:
        print("DreyGram: tema roxo ja aplicado")
        return

    m = re.search(r"(?m)^([ \t]*)ThemeInfo\s+applyingTheme\s*=\s*null\s*;", t)
    if not m:
        sys.exit("ERRO: ponto de insercao do tema (ThemeInfo applyingTheme) nao encontrado em Theme.java. "
                 "Ponha TEMA_ROXO = False em visual.py para gerar so com a logo.")
    bloco = THEME_BLOCK.replace("__I__", m.group(1))
    t = t[:m.start()] + bloco.lstrip("\n") + "\n" + t[m.start():]

    # sem isso, celulares em modo escuro cairiam no tema "Dark Blue" em vez do roxo
    t, n = re.subn(
        r'(selectedAutoNightType\s*=\s*\w+\.getInt\(\s*"selectedAutoNightType"\s*,\s*)[^;()]*(\)\s*;)',
        r"\1AUTO_NIGHT_TYPE_NONE\2", t)
    theme.write_text(t, encoding="utf-8")
    print(f"DreyGram: tema roxo escuro \U0001F49C padrao aplicado (base={base.name}, auto-noite desligado={n})")
    if not n:
        print("AVISO: auto-noite padrao nao encontrado; em celular com modo escuro o app pode abrir no tema escuro")


def aplicar(root, here):
    root, here = Path(root), Path(here)
    if LOGO_ROXA:
        aplicar_logo(root, here)
    if TEMA_ROXO:
        aplicar_tema(root)
