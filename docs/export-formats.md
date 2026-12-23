# Export formats

Entry point: [ExportEngine](../app/src/main/java/com/ethran/notable/io/ExportEngine.kt).
Put each new format in its own helper file. Include your name and contact details in a comment
at the top. You're responsible for maintaining the format.

Overview
- Entrypoint: ExportEngine.export(target, format, options) — returns a message for the snackbar.
  It first flushes pending editor edits to the database (`PageSaver.saveAll()`), since exporters
  read pages from the DB; if that fails the export is cancelled.
- Callers: the export screen ([ExportView](../app/src/main/java/com/ethran/notable/ui/views/ExportView.kt),
  [ExportViewModel](../app/src/main/java/com/ethran/notable/ui/viewmodels/ExportViewModel.kt)), opened by
  "Export…" in the editor menu and by Export in the notebook dialog. It offers PDF, Xopp and images
  (PNG or JPEG). In a notebook, pages are chosen by tapping their thumbnails, with Select all / Select
  none, or by typing a range list ("1-3, 10"); the grid and the field show the same selection. The
  editor starts from the current page, the notebook dialog from all pages. A quick page has no page
  choice. "Save to" exports into Documents/notable, or into a folder chosen with the system folder
  picker (`ExportOptions.targetFolderUri`, kept with a persistable permission). "Include the page
  background" (on by default) can leave PDF and image backgrounds out; it is greyed for Xopp, whose
  export doesn't write backgrounds yet.
- Linked export: a notebook with `linkedExternalUri` set (notebook dialog) is written as XOPP to that
  location every time the editor closes (`exportToLinkedFileAsync`, overwrite on).
- Targets:
    - Book(bookId, pages): all pages of a notebook, or only the 1-based page numbers in `pages`, in
      the notebook's order. Such an export is named after its pages (`Title-p1-3_10`); its images keep
      the notebook's page numbers. `parsePageRanges`/`formatPageRanges` read and write "1-3, 10"
    - Page(pageId): a single page
- Options (ExportOptions):
    - targetFolderUri: destination directory (SAF or file://)
    - overwrite: best-effort replacement of existing files (currently **not working** - replaces all the files.)
    - fileName: base name override (extension added automatically)
    - includeBackground: PDF and images draw the page background; off, the page is drawn on a blank
      background (`withoutBackground`). Xopp ignores it.

Page size, for every format (`exportSize`)
- Rotating the device must leave the export unchanged. Omit editor-only guides
  such as margin and pagination lines.
- A page with a sheet exports as exactly its sheet. In PDF and images, what lies beside it (ink
  in the margins) is left out. A .xopp keeps editable ink beside the sheet, off the page.
  A linked notebook's .xopp is written this way on close.
- An infinite page expands to fit its content. Its minimum width is the screen's short side
  and its minimum height is the long side. Wide content makes a wider page without clipping ink.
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
    - Each page is A4 wide and as tall as its sheet or content. Images and strokes with at
      least two points are kept, even beside the sheet. Single-point dots are skipped.

### Minimal interface for new exporters
- For XOPP, `ExportEngine` passes an `ExportTarget` and an output stream to
  [XoppFile](../app/src/main/java/com/ethran/notable/io/XoppFile.kt). The writer loads the
  book and page data from repositories. Moving those reads into `ExportEngine` is a future change.
- Follow the current writer signature:

```kotlin
// Write the entire file into the provided OutputStream.
// Do not close 'output'; the caller manages it.
suspend fun writeToMyFormatStream(target: ExportTarget, output: OutputStream)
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

### Default file naming and folders
- Default location: Documents/notable/<subfolder>
    - Subfolder (createSubfolderName):
        - Book (any format) and page in a book: hierarchy + book title folder, so a page and its
          notebook export side by side
        - Quick page: page’s hierarchy
- File name (createFileName):
    - Book: BookTitle
    - Page in a book: BookTitle-p<PageNumber> (or “p_” if unknown)
    - Quick page: quickpage-<timestamp>

Rendering and pagination depend on `GlobalAppSettings`.
