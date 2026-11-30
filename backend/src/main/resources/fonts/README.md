# Report PDF font

`NotoSansTC-Regular.ttf` is embedded (as a glyph subset) into every exported HR report PDF so that Traditional
Chinese and English text render identically on every machine .

| Item            | Value                                                                                                                |
| --------------- | -------------------------------------------------------------------------------------------------------------------- |
| Font            | Noto Sans TC, static Regular instance (wght = 400)                                                                   |
| Licence         | SIL Open Font License 1.1 (`OFL.txt` in this folder)                                                                 |
| Upstream file   | https://github.com/google/fonts/raw/3be1884c48c3e45b52ecc725676a08f87776373e/ofl/notosanstc/NotoSansTC%5Bwght%5D.ttf |
| Upstream commit | google/fonts `3be1884c48c3e45b52ecc725676a08f87776373e`                                                              |
| Upstream sha256 | `864727d210d54f2537bbe23b3a839436c3992af72de9322af5270897246bd44f`                                                   |
| Instancing      | fontTools 4.60.1 `instancer` (`wght=400`), see `scripts/build-report-font.sh`                                        |
| Result sha256   | `0d756005322e271d52f4db231864af8b46c6418ad4e2f6444e516443c4d9844f`                                                   |

Why a static instance: PDFBox 3.0.8 embeds TrueType glyph outlines but does not apply variable-font (`fvar`/`gvar`)
deltas, so the variable upstream file would render at its default master only and with a much larger file.
