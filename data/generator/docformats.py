"""Deterministic, standard-library-only writers for the demo knowledge documents.

* ``pdf_bytes``  - minimal PDF 1.4 with a real text layer (Helvetica / WinAnsi). Only Latin-1 text is allowed, so
                   the PDF documents are the English ones. No timestamps, fixed object order -> byte-identical output.
* ``docx_bytes`` - minimal WordprocessingML package with real Heading 1 / Heading 2 styles (Apache Tika maps them to
                   h1 / h2), fixed core properties and fixed ZIP timestamps.

A document is a list of blocks: ("h1", text), ("h2", text), ("p", text), ("li", text).
"""
from __future__ import annotations

import io
import textwrap
import zipfile
from xml.sax.saxutils import escape

ZIP_DATE = (2026, 11, 24, 0, 0, 0)
FIXED_TIME = "2026-11-24T00:00:00Z"

# ---------------------------------------------------------------- PDF

PAGE_W, PAGE_H = 595, 842  # A4 in points
MARGIN_X, TOP, BOTTOM = 64, 780, 70
STYLE = {"h1": ("F2", 16, 26, 70), "h2": ("F2", 12.5, 20, 84), "p": ("F1", 10.5, 14.5, 98), "li": ("F1", 10.5, 14.5, 94)}


def _pdf_text(s: str) -> str:
    s.encode("latin-1")  # raises for characters the standard fonts cannot show
    return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def _layout(blocks: list[tuple[str, str]], break_before: set[int]) -> list[list[tuple[str, float, float, str]]]:
    """Return pages of (font, size, y, text) lines."""
    pages: list[list[tuple[str, float, float, str]]] = [[]]
    y = TOP
    for i, (kind, text) in enumerate(blocks):
        font, size, leading, width = STYLE[kind]
        if i in break_before and pages[-1]:
            pages.append([])
            y = TOP
        lines = textwrap.wrap(text, width=width) or [""]
        if kind == "li":
            lines = ["- " + lines[0]] + ["  " + ln for ln in lines[1:]]
        needed = leading * len(lines) + (8 if kind in ("h1", "h2") else 4)
        if y - needed < BOTTOM:
            pages.append([])
            y = TOP
        if kind in ("h1", "h2") and pages[-1]:
            y -= 6
        for ln in lines:
            pages[-1].append((font, size, y, ln))
            y -= leading
        y -= 4
    return pages


def pdf_bytes(title: str, blocks: list[tuple[str, str]], break_before: set[int] | None = None) -> bytes:
    pages = _layout(numbered(blocks), break_before or set())
    objects: list[bytes] = []

    def add(body: bytes) -> int:
        objects.append(body)
        return len(objects)

    catalog = add(b"")  # placeholder, filled below
    pages_obj = add(b"")
    f1 = add(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
    f2 = add(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")
    page_ids = []
    total = len(pages)
    for n, lines in enumerate(pages, start=1):
        ops = []
        for font, size, y, text in lines:
            ops.append(f"BT /{font} {size} Tf {MARGIN_X} {y:.1f} Td ({_pdf_text(text)}) Tj ET")
        ops.append(f"BT /F1 8 Tf {MARGIN_X} 40 Td ({_pdf_text(title)} - page {n} of {total}) Tj ET")
        stream = "\n".join(ops).encode("latin-1")
        content = add(b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream")
        page_ids.append(add(
            b"<< /Type /Page /Parent %d 0 R /MediaBox [0 0 %d %d] /Resources << /Font << /F1 %d 0 R /F2 %d 0 R >> >> "
            b"/Contents %d 0 R >>" % (pages_obj, PAGE_W, PAGE_H, f1, f2, content)))
    info = add(b"<< /Title (%s) /Producer (PeopleMind demo generator) >>" % _pdf_text(title).encode("latin-1"))
    objects[catalog - 1] = b"<< /Type /Catalog /Pages %d 0 R >>" % pages_obj
    kids = b" ".join(b"%d 0 R" % p for p in page_ids)
    objects[pages_obj - 1] = b"<< /Type /Pages /Kids [%s] /Count %d >>" % (kids, len(page_ids))

    out = io.BytesIO()
    out.write(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets = []
    for i, body in enumerate(objects, start=1):
        offsets.append(out.tell())
        out.write(b"%d 0 obj\n" % i + body + b"\nendobj\n")
    xref = out.tell()
    out.write(b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1))
    for off in offsets:
        out.write(b"%010d 00000 n \n" % off)
    out.write(b"trailer\n<< /Size %d /Root %d 0 R /Info %d 0 R >>\nstartxref\n%d\n%%%%EOF\n"
              % (len(objects) + 1, catalog, info, xref))
    return out.getvalue()


# ---------------------------------------------------------------- DOCX

W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

CONTENT_TYPES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
<Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
<Override PartName="/docProps/app.xml" ContentType="application/vnd.openxmlformats-officedocument.extended-properties+xml"/>
</Types>"""

ROOT_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>
<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties" Target="docProps/app.xml"/>
</Relationships>"""

DOC_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

STYLES = f"""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="{W_NS}">
<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
<w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr><w:rPr><w:b/><w:sz w:val="32"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="1"/></w:pPr><w:rPr><w:b/><w:sz w:val="26"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="ListParagraph"><w:name w:val="List Paragraph"/><w:basedOn w:val="Normal"/></w:style>
</w:styles>"""

APP = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties"><Application>PeopleMind demo generator</Application></Properties>"""


def _core(title: str) -> str:
    return f"""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
<dc:title>{escape(title)}</dc:title><dc:creator>PeopleMind demo generator</dc:creator>
<dcterms:created xsi:type="dcterms:W3CDTF">{FIXED_TIME}</dcterms:created><dcterms:modified xsi:type="dcterms:W3CDTF">{FIXED_TIME}</dcterms:modified>
</cp:coreProperties>"""


def _paragraph(kind: str, text: str) -> str:
    style = {"h1": "Heading1", "h2": "Heading2", "li": "ListParagraph"}.get(kind)
    ppr = f'<w:pPr><w:pStyle w:val="{style}"/></w:pPr>' if style else ""
    if kind == "li":
        text = "• " + text
    return f'<w:p>{ppr}<w:r><w:t xml:space="preserve">{escape(text)}</w:t></w:r></w:p>'


def docx_bytes(title: str, blocks: list[tuple[str, str]]) -> bytes:
    body = "".join(_paragraph(k, t) for k, t in blocks)
    document = (f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<w:document xmlns:w="{W_NS}"><w:body>{body}'
                '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:body></w:document>')
    parts = [("[Content_Types].xml", CONTENT_TYPES), ("_rels/.rels", ROOT_RELS), ("word/document.xml", document),
             ("word/_rels/document.xml.rels", DOC_RELS), ("word/styles.xml", STYLES),
             ("docProps/core.xml", _core(title)), ("docProps/app.xml", APP)]
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        for name, data in parts:
            info = zipfile.ZipInfo(name, date_time=ZIP_DATE)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            z.writestr(info, data.encode("utf-8"), compresslevel=9)
    return buf.getvalue()


# ---------------------------------------------------------------- Markdown / text

def markdown_bytes(blocks: list[tuple[str, str]]) -> bytes:
    out = []
    for kind, text in blocks:
        if kind == "h1":
            out.append(f"# {text}\n")
        elif kind == "h2":
            out.append(f"## {text}\n")
        elif kind == "li":
            out.append(f"- {text}")
            continue
        else:
            out.append(text + "\n")
    # list items are written without a blank line between them; a blank line after each list
    text = ""
    for i, line in enumerate(out):
        text += line + "\n"
        if line.startswith("- ") and (i + 1 == len(out) or not out[i + 1].startswith("- ")):
            text += "\n"
    return text.rstrip("\n").encode("utf-8") + b"\n"


def numbered(blocks: list[tuple[str, str]]) -> list[tuple[str, str]]:
    """Number the section headings ("1. Purpose") - used for PDF and TXT, which have no heading markup."""
    out, n = [], 0
    for kind, text in blocks:
        if kind == "h2":
            n += 1
            text = f"{n}. {text}"
        out.append((kind, text))
    return out


def text_bytes(blocks: list[tuple[str, str]]) -> bytes:
    """Plain text: title line, numbered section headings, paragraphs separated by blank lines."""
    out = []
    for kind, text in numbered(blocks):
        if kind == "li":
            out.append(f"  * {text}")
            continue
        out.append(text)
        out.append("")
    return ("\n".join(out).rstrip("\n") + "\n").encode("utf-8")
