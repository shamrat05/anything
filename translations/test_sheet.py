import csv
from pathlib import Path
import re
import shutil
import tempfile
import unittest
from unittest.mock import patch

import sheet


class SheetTests(unittest.TestCase):
    def test_references(self):
        available = set()
        used = set()
        for source in ("main", "debug", "release", "play", "funding", "github", "full", "ocr", "studyDictation"):
            root = sheet.ROOT / source
            for xml in (root / "res/values").glob("*.xml"):
                for node in sheet.parse(xml):
                    if node.tag in sheet.FILES:
                        available.add(("array" if node.tag == "string-array" else node.tag, node.get("name")))
            for file in root.rglob("*"):
                if file.suffix in {".java", ".kt"}:
                    used.update(re.findall(r"(?<!android\.)\bR\.(string|plurals|array)\.(\w+)", file.read_text("utf8")))
        print(len(used), "distinct references")
        self.assertFalse(used - available, used - available)

    def test_catalog(self):
        rows, groups = sheet.catalog()
        self.assertTrue(all(text.strip() for _, text in rows.values()))
        for (_, kind, _), entries in groups.items():
            if kind == "plurals":
                self.assertIn("other", dict((suffix, key) for key, suffix in entries))
        with tempfile.TemporaryDirectory() as folder:
            output = Path(folder) / "sheet.csv"
            sheet.export(output)
            with output.open(encoding="utf-8-sig", newline="") as f:
                data = list(csv.reader(f))
            self.assertEqual(data[0], sheet.HEADER)
            self.assertEqual(len(data) - 1, len(rows))
            for key, context, text, *empty in data[1:]:
                self.assertEqual(rows[key], (context, text))
                self.assertFalse(any(empty))

    def test_round_trip(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            src = root / "main/res"
            (src / "values").mkdir(parents=True)
            (src / "xml").mkdir()
            shutil.copy(sheet.ROOT / "main/res/xml/app_locales.xml", src / "xml")
            for name in sheet.FILES.values():
                shutil.copy(sheet.ROOT / "main/res/values" / name, src / "values")
            with patch.object(sheet, "ROOT", root):
                path = root / "test.csv"
                sheet.export(path)
                with path.open(encoding="utf-8-sig", newline="") as f:
                    rows = {r[0]: r for r in list(csv.reader(f))[1:]}
                # Exercise English source data in an isolated test-only locale.
                sample = {}
                for xml in (self.original / "main/res/values").glob("*.xml"):
                    for n in sheet.parse(xml):
                        if n.tag not in sheet.FILES:
                            continue
                        name = n.get("name")
                        if name == "app_language_title":
                            sample[name] = sheet.decode(n.text)
                        elif name in ("browser_transfer_ui_queue_categories", "home_count_results"):
                            for i, item in enumerate(n.findall("item")):
                                sample[name + "[" + item.get("quantity", str(i)) + "]"] = sheet.decode(item.text)
                self.assertIn("home_count_results[other]", sample)
                self.assertIn("browser_transfer_ui_queue_categories[0]", sample)
                for k, value in sample.items():
                    rows[k][sheet.HEADER.index("Your language 1")] = value

                def save(data):
                    with path.open("w", encoding="utf8", newline="") as f:
                        writer = csv.writer(f)
                        writer.writerow(sheet.HEADER)
                        writer.writerows(data)

                entries = [rows[k] for k in sample]
                for invalid in (entries + [entries[0]], [["unknown"] + entries[0][1:]],
                                [rows["browser_transfer_ui_queue_categories[0]"]]):
                    save(invalid)
                    with self.assertRaises(ValueError):
                        sheet.import_sheet(path, "zz", "Your language 1")
                self.assertFalse((src / "values-zz").exists())
                save(entries)
                sheet.import_sheet(path, "zz", "Your language 1")
                sheet.import_sheet(path, "zz", "Your language 1")
                found = {}
                for xml in (src / "values-zz").glob("*.xml"):
                    for n in sheet.parse(xml):
                        if n.tag == "string":
                            found[n.get("name")] = sheet.decode(n.text)
                        else:
                            for i, item in enumerate(n):
                                found[n.get("name") + "[" + item.get("quantity", str(i)) + "]"] = sheet.decode(item.text)
                self.assertEqual(found, sample)

    original = sheet.ROOT

    def test_format(self):
        sheet.check_format("%1$s %2$d", "%2$d %1$s", "example")
        for bad in ("%1$d", "%1$s %1$s", "%s", "%1$s %", "%1$s %2$s", ""):
            with self.assertRaises(ValueError):
                sheet.check_format("%1$s", bad, "example")
        for text in [' & < " > \n \t \\', "'%1$s'", "@string/example", "?attr/foo"]:
            self.assertEqual(sheet.decode(sheet.encode(text)), text)
        for code in ("../ru", "en", "en-US", "/es", "ru/../fr"):
            with self.assertRaises(ValueError):
                sheet.folder(code)


if __name__ == "__main__":
    unittest.main()
