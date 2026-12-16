"""Anything's translator exchange. Python 3.10+, standard library only."""
import argparse
import csv
from collections import Counter, defaultdict
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1] / "app/src"
LANGS = dict(ru="Russian", es="Spanish", hi="Hindi", bn="Bengali", ar="Arabic",
             pt="Portuguese", fr="French", de="German", id="Indonesian")
CUSTOM = ["Your language " + str(i) for i in range(1, 4)]
HEADER = ["key", "context/source", "English", *LANGS.values(), *CUSTOM, "translator notes"]
FILES = {"string": "strings.xml", "string-array": "arrays.xml", "plurals": "plurals.xml"}
FORMS = "one other zero two few many".split()
ANDROID = "{http://schemas.android.com/apk/res/android}name"
ET.register_namespace("android", ANDROID[1:-1])
ET.register_namespace("tools", "http://schemas.android.com/tools")
TOKEN = re.compile(r"%%|%(?:\d+\$)?(?:\.\d+)?[sdf]")
ESC = {"n": "\n", "t": "\t", "r": "\r", "'": "'", '"': '"', "\\": "\\", "@": "@", "?": "?"}


def decode(raw):
    text = raw[1:-1] if raw.startswith('"') and raw.endswith('"') else raw
    return re.sub(r"\\(u[0-9a-fA-F]{4}|.)", lambda m:
                  chr(int(m[1][1:], 16)) if m[1].startswith("u") else ESC[m[1]], text)


def encode(text):
    escaped = text.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\t", "\\t")
    if escaped.startswith(("@", "?")):
        escaped = "\\" + escaped
    return '"' + escaped + '"'


def parse(path):
    return ET.parse(path, parser=ET.XMLParser(target=ET.TreeBuilder(insert_comments=True))).getroot()


def ensure(ok, message):
    if not ok:
        raise ValueError(message)


def references():
    sites = {}
    for module in ("main", "debug", "funding", "play", "release", "github", "full", "ocr", "studyDictation"):
        for path in sorted((ROOT / module).glob("java/**/*.java")):
            for match in re.finditer(r"(?<!android\.)\bR\.(?:string|plurals|array)\.(\w+)", path.read_text("utf8")):
                sites.setdefault(match[1], path.name)
    return sites


def catalog():
    sites = references()
    rows = {}
    groups = defaultdict(list)
    for module in ("main", "funding", "debug"):
        for path in sorted((ROOT / module / "res/values").glob("*.xml")):
            feature = path.stem
            for node in parse(path):
                if node.tag is ET.Comment:
                    feature = node.text.strip()
                    continue
                if node.tag not in FILES or node.get("translatable") == "false":
                    continue
                name = node.attrib["name"]
                values = {"": node}
                if node.tag == "string-array":
                    values = {str(i): item for i, item in enumerate(node.findall("item"))}
                if node.tag == "plurals":
                    forms = {i.attrib["quantity"]: i for i in node.findall("item")}
                    ensure(len(forms) == len(node.findall("item")), "Duplicate quantity " + name)
                    values = {f: forms.get(f, forms["other"]) for f in FORMS}
                for suffix, item in values.items():
                    key = name + ("[" + suffix + "]" if suffix else "")
                    ensure(key not in rows, "Duplicate key " + key)
                    ensure(not len(item) and (item.text or "").strip(), "Blank or styled text " + key)
                    english = decode(item.text)
                    ensure(english.strip(), "Empty English " + key)
                    context = f"{module} / {sites.get(name, feature)} / {path.name}"
                    if node.tag == "plurals" and suffix not in forms:
                        context += " (English other)"
                    rows[key] = (context, english)
                    groups[module, node.tag, name].append((key, suffix))
    return rows, groups


def export(path):
    rows, _ = catalog()
    with path.open("w", encoding="utf-8-sig", newline="") as file:
        out = csv.writer(file, quoting=csv.QUOTE_ALL, lineterminator=chr(10))
        out.writerow(HEADER)
        for key, (source, value) in rows.items():
            out.writerow([key, source, value, *([""] * (len(HEADER) - 3))])
    print(f"{len(rows)} English rows exported")


def check_format(source, target, key):
    expected = Counter(TOKEN.findall(source))
    ensure(expected == Counter(TOKEN.findall(target)), "Placeholder mismatch " + key)
    if expected:
        ensure("%" not in TOKEN.sub("", target), "Invalid percent escape " + key)
    else:
        ensure(source.count("%") == target.count("%"), "Unexpected percent sign " + key)
    ensure(not re.search(r"[\x00-\x08\x0b-\x1f\ufffe\uffff]", target), "Invalid XML " + key)


def read_sheet(path, column, rows):
    values, seen = {}, set()
    with path.open(encoding="utf-8-sig", newline="") as file:
        data = csv.reader(file, strict=True)
        ensure(next(data, None) == HEADER, "Unexpected column names or order")
        for line in data:
            ensure(len(line) == len(HEADER), f"Wrong column count at line {data.line_num}")
            key = line[0]
            ensure(key in rows, "Unknown key " + key)
            ensure(key not in seen, "Duplicate sheet key " + key)
            seen.add(key)
            ensure(line[2] == rows[key][1], "Stale or edited English " + key)
            value = line[HEADER.index(column)].replace("\r\n", "\n")
            if value:
                ensure(value.strip(), "Whitespace only " + key)
                check_format(line[2], value, key)
                values[key] = value
    ensure(values, "No translations in " + column)
    return values


def folder(locale):
    ensure(re.fullmatch("[a-z]{2,3}(?:-[A-Z]{2})?", locale) and locale.split("-")[0] != "en",
           "Use a non-English language code, optionally with a region")
    return "values-" + locale.replace("-", "-r")


def import_sheet(path, locale, column=None, dry=False):
    directory = folder(locale)
    column = column or LANGS.get(locale.split("-")[0])
    ensure(column in [*LANGS.values(), *CUSTOM], "Specify a translation column with --column")
    rows, groups = catalog()
    ensure(column in CUSTOM or LANGS.get(locale.split("-")[0]) == column,
           "Language code and column do not match")
    values = read_sheet(path, column, rows)
    updates = {}
    for (module, tag, name), items in groups.items():
        selected = [(s, values[k]) for k, s in items if k in values]
        if not selected:
            continue
        if tag == "string-array":
            ensure(len(selected) == len(items), "Incomplete array " + name)
        if tag == "plurals":
            ensure("other" in dict(selected), "Missing other form " + name)
        updates[module, tag, name] = selected
    documents, changed, index = {}, set(), {}
    for module in ("main", "funding", "debug"):
        for dest in (ROOT / module / "res" / directory).glob("*.xml"):
            documents[dest] = parse(dest)
            for n in documents[dest]:
                if n.tag in FILES:
                    ident = module, n.tag, n.attrib["name"]
                    ensure(ident not in index, "Duplicate target " + str(ident))
                    index[ident] = dest, n
    for ident, selected in updates.items():
        module, tag, name = ident
        if ident in index:
            dest, node = index[ident]
        else:
            dest = ROOT / module / "res" / directory / FILES[tag]
            node = ET.SubElement(documents.setdefault(dest, ET.Element("resources")), tag, name=name)
        changed.add(dest)
        if tag == "string-array":
            node[:] = []
        for suffix, value in selected:
            item = node
            if tag == "string-array":
                item = ET.SubElement(node, "item")
            if tag == "plurals":
                item = node.find(f"item[@quantity='{suffix}']")
                if item is None:
                    item = ET.SubElement(node, "item", quantity=suffix)
            item.text = encode(value)
            ensure(decode(item.text) == value, "Escaping failed " + name)
    config = ROOT / "main/res/xml/app_locales.xml"
    languages = documents[config] = parse(config)
    if any(m == "main" for m, _, _ in updates) and locale not in {n.get(ANDROID) for n in languages}:
        ET.SubElement(languages, "locale", {ANDROID: locale})
        changed.add(config)
    output = {}
    for dest in changed:
        ET.indent(documents[dest], space="    ")
        xml = ET.tostring(documents[dest], encoding="utf-8", xml_declaration=True) + b"\n"
        ET.fromstring(xml)
        output[dest] = xml
    if not dry:
        for dest, data in output.items():
            dest.parent.mkdir(exist_ok=True, parents=True)
            temp = dest.with_suffix(".xml.tmp")
            with temp.open("xb") as f:
                f.write(data)
            temp.replace(dest)
    print(f"{len(values)} validated rows, {len(output)} files" + (" (dry run)" if dry else ""))


def coverage(locale):
    """Report actual missing resources even where Android lint allows fallback."""
    directory = folder(locale)
    _, groups = catalog()
    found = set()
    for module in ("main", "funding", "debug"):
        for path in (ROOT / module / "res" / directory).glob("*.xml"):
            for node in parse(path):
                if node.tag in FILES:
                    found.add((module, node.tag, node.attrib["name"]))
    missing = groups.keys() - found
    for module, kind, name in sorted(missing):
        print(module, kind, name)
    print(f"{len(missing)} of {len(groups)} translatable resources missing for {locale}")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="command", required=True)
    sub.add_parser("export").add_argument("sheet", type=Path)
    sub.add_parser("coverage").add_argument("locale")
    imp = sub.add_parser("import")
    imp.add_argument("sheet", type=Path)
    imp.add_argument("locale")
    imp.add_argument("--column")
    imp.add_argument("--dry-run", action="store_true")
    args = cli.parse_args()
    try:
        if args.command == "export":
            export(args.sheet)
        elif args.command == "coverage":
            coverage(args.locale)
        else:
            import_sheet(args.sheet, args.locale, args.column, args.dry_run)
    except (OSError, ValueError, csv.Error, ET.ParseError) as error:
        cli.error(str(error))
