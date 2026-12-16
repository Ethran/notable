# Export formats

Short reference for contributors working with ExportEngine.

Maintainers
- Every new export format must live in its own helper file. Add your name and contact at the top of that file as a comment. You are responsible for maintaining that format going forward.

Overview
- Entrypoint: ExportEngine.export(target, format, options) — returns a message for the snackbar.
  It first flushes pending editor edits to the database (`PageSaver.saveAll()`), since exporters
  read pages from the DB; if that fails the export is cancelled.
- Callers: the editor menu (page: PDF/PNG/JPEG/XOPP; book: PDF/PNG/XOPP) and the notebook dialog
  (book: PDF/XOPP).
- Linked export: a notebook with `linkedExternalUri` set (notebook dialog) is written as XOPP to that
  location every time the editor closes (`exportToLinkedFileAsync`, overwrite on).
- Targets:
    - Book(bookId): all pages of a notebook
    - Page(pageId): a single page
- Options (ExportOptions):
    - targetFolderUri: destination directory (SAF or file://)
    - overwrite: best-effort replacement of existing files (currently **not working** - replaces all the files.)
    - fileName: base name override (extension added automatically)

Page size, for every format (`exportSize`)
- Output must not depend on screen size or orientation, and must omit editor-only
  guides such as margins and pagination lines.
- A page with a sheet exports as exactly its sheet. In PDF and images, what lies beside it (ink
  in the margins) is left out. A .xopp keeps everything, since its strokes stay editable: ink
  beside the sheet stays, off the page. A linked notebook's .xopp is written this way on close.
- An infinite page exports its content, at least the screen held upright. It does not change as
  the device turns, and its ink is never cut off: wide content makes a wider, smaller-scaled page.
- PDF and .xopp scale that width to A4's (`exportScale`).
- .xopp import makes infinite pages, scaling A4's width to this screen's short side. A page that
  was wider than that when exported (a sheet held sideways, wide ink, another device's page) comes
  back narrowed to this screen, not at its own size.

Currently supported formats
Core (Maintainer: @Ethran)
- PDF
    - Book: multi-page; pagination via GlobalAppSettings.current.paginatePdf
    - Page: single page (or paginated)
    - A page with a sheet is one PDF page of the sheet's proportions, paginated or not
      (`onePdfPage`). An infinite page is cut into the A4 pages its content needs with pagination
      (`a4PdfPages`), or is one PDF page of its export size without it
- PNG
    - Book: <file>-p1.png, <file>-p2.png, …
    - Page: single PNG, the page's export size
- JPEG
    - Same as PNG
- XOPP (Xournal++)
    - Book/Page: gzipped XML via XoppFile.writeToXoppStream
    - Includes tools, colors, pressure-derived widths; images embedded as base64
    - Each page is A4 wide, as tall as its sheet (or content); every stroke and image is kept,
      also beside the sheet, except strokes with fewer than three points, which are skipped

### Minimal interface for new exporters
- Keep in mind that the export logic should evolve so ExportEngine provides the data and the format handler does the rest (similar to imports). See TODO in ExportEngine.
- Put your exporter logic in a separate helper file (e.g., MyFormatExport.kt).
- Implement a stream writer similar to XoppFile:

```kotlin
// Write the entire file into the provided OutputStream.
// Do not close 'output'; the caller manages it.
fun writeToMyFormatStream(target: ExportTarget, output: OutputStream)
```

- Wire it in ExportEngine.export:
    - Add an enum value to ExportFormat
    - In export(), dispatch to a handler that calls:
```kotlin
// Inside ExportEngine
saveStream(
    folderUri = folderUri,
    fileName = baseFileName,
    extension = "<ext>",
    mimeType = "<mime>",
    overwrite = options.overwrite
) { out -> MyFormatExport(context).writeToMyFormatStream(target, out) }
```

- For per-page image-like formats, mirror exportAsImages behavior (file naming: <base>-pN.<ext>)
- The codebase is not perfect; if you know how to improve how exports are handled, feel free to open a PR

### Default file naming and folders
- Default location: Documents/notable/<subfolder>
    - Subfolder (createSubfolderName):
        - Book (PDF/XOPP): book hierarchy (no extra book folder)
        - Book (PNG/JPEG): hierarchy + book title folder
        - Page in a book: hierarchy + book title folder
        - Quick page: page’s hierarchy
- File name (createFileName):
    - Book: BookTitle
    - Page in a book: BookTitle-p<PageNumber> (or “p_” if unknown)
    - Quick page: quickpage-<timestamp>

### Caveats
- Rendering and pagination depend on GlobalAppSettings
- Avoid main-thread work
- Not all URIs are tested; there might be errors

Related files
- app/src/main/java/com/ethran/notable/io/ExportEngine.kt
- app/src/main/java/com/ethran/notable/io/XoppFile.kt