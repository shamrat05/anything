# Translate Anything

## Already translated the Android XML?

For Russian, [fork Anything](https://github.com/shamrat05/anything/fork) and include the **translations** branch. Start your work from that branch. Add your files at these paths.

- `app/src/main/res/values-ru/strings.xml`
- `app/src/main/res/values-ru/plurals.xml`
- `app/src/main/res/values-ru/arrays.xml`

[Open a pull request](https://github.com/shamrat05/anything/compare/translations...translations?expand=1) with **shamrat05/anything** and **translations** as the base. Choose your fork and working branch under “compare across forks”. Mention the app version you translated and any uncertain keys. A first pass is welcome. Leave missing entries out. Keep resource names, placeholder numbers and types, and array order intact. Include the plural forms your language uses, including other.

You can also attach a ZIP containing only the translated XML to [issue #1](https://github.com/shamrat05/anything/issues/1). Do not include an APK or private files. The maintainer will check the keys and test the translation. There is no need to edit Java, change the language picker or transfer existing work into the spreadsheet.

## Prefer a spreadsheet?

[Download the English template](https://raw.githubusercontent.com/shamrat05/anything/translations/translations/Anything.csv). Partial contributions are welcome. If you already submitted XML, fill only additional keys.

Open **Anything.csv** as UTF-8 with comma separators. In a spreadsheet app, import the columns as plain text and turn on text wrapping. Freeze the first row and the first three columns if helpful.

1. Choose your language column. For an unlisted language use **Your language 1**, **2** or **3** and tell the maintainer the language and region.
2. Translate the **English** cell in each row. Leave unknown translations blank. Keep the key, source, English and header unchanged. The source gives the Android build variant, a calling file or feature, and the XML file.
3. Keep every placeholder exactly, including its number and type. You may reorder numbered placeholders. For example, `%1$s` is text and `%2$d` is an integer. Keep `%%` for a literal percent in a formatted message. Use ordinary quotes, apostrophes, ampersands and line breaks. The importer escapes them.
4. Keys ending in a number in brackets are ordered choices. Translate the whole list in place. Keys ending in a word in brackets are plural forms. Fill **other** and the forms your language uses. Russian uses one, few, many and other. Arabic uses zero, one, two, few, many and other. When English lacks a particular form the source says **English other** and the English cell repeats the actual English fallback.
5. Put questions in **translator notes**. Save a copy as CSV UTF-8. Attach your filled copy to the translation issue. Never include private paths, credentials or signing material.

## For maintainers

Use Python 3.10 or later from the project root. No third-party packages are required. Keep received files separate from the generated blank template. Check changes from a clean task branch or a local backup before importing.

```sh
python translations/sheet.py export translations/Anything.csv
python translations/sheet.py import received.csv ru --dry-run
python translations/sheet.py import received.csv ru
python translations/sheet.py import contributor.csv it --column "Your language 1" --dry-run
python translations/sheet.py coverage bn
python -B translations/test_sheet.py
```

Only import reviewed translations. Remove the dry-run flag to apply changes. Use a two or three letter language code, optionally followed by a region like pt-BR. Existing entries are updated in their original XML files. New entries go into strings.xml, arrays.xml and plurals.xml in the respective source set. Empty cells leave existing translations alone. A main translation registers the language in app_locales.xml, which also drives the in-app picker on Android 13 and newer. Review coverage and test the language before shipping.

The importer checks the header, unknown and duplicate keys, changed English, blank-only text, placeholder counts and types, XML validity, complete arrays and the required plural fallback. It accepts a subset of rows. English resources use plain text. Styled XML requires a separate review before export. Keep product and variant identifiers and the four punctuation-only layout templates out of the sheet.

Run the Android build and lint after import. The translation coverage command reports missing resource groups even for keys currently allowed to fall back to English. Check individual plural forms separately. Remove the per-key MissingTranslation exceptions when real translations cover all supported languages. Test plural forms, long labels, accessibility, menu actions and RTL positioning on a device.

```sh
./gradlew :app:assembleFullDebug :app:testFullDebugUnitTest :app:lintFullDebug :app:lintGithubRelease
```

This branch contains production English text resources and optional funding copy. The public repository is a source snapshot. Android build commands require the full project. The CSV tools run from this checkout with Python alone.
