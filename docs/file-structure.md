# Project structure

A concise map of the codebase so you can find things fast and know where new code belongs.

app/src/main/AndroidManifest.xml
- Component declarations.

com.ethran.notable/
- MainActivity.kt — The single activity: storage check, deep links received, snack and sync bridges, Compose root.
- NotableApp.kt — The `Application` (Hilt entry point, crash handler, Onyx SDK setup, PDF receiver lifecycle).

- data/ — Data and persistence
    - db/ — Room database (Db.kt), entities (Notebook, Page, Stroke, Image, Folder, Kv, sync state), DAOs/repositories, migrations (Migrations.kt), the points of a stroke (StrokePoints.kt) and their encoding (EncodePolyline.kt, StrokePointConverter.kt, StrokeReencoding.kt), settings storage (`KvProxy` in Kv.kt; CryptoHelper.kt encrypts the sync password).
    - datastore/ — App settings (AppSettings.kt, `GlobalAppSettings`) and the editor settings cache (EditorSettingCacheManager.kt).
    - events/ — `AppEvent` and `AppEventBus`: domain events turned into snacks by the UI (see `docs/snacks.md`).
    - model/ — Common data types (BackgroundType, SimplePointF, SheetSize, PageFormat, FitMode).
    - AppRepository.kt — Main entry point for data operations, coordinating multiple repositories.
    - PageContent.kt — Strokes and images of one or more pages (`PageContent`), and a change of them (`PageEdit`).
    - CachedBackground.kt — A background bitmap shared by pages that use the same file and PDF page.
    - PageDataManager.kt — In-memory page content (strokes, images, backgrounds) by page id: loading, held pages, unsaved edits.
    - PageCache.kt — Cache sizing and eviction policy for PageDataManager.
    - PageMemoryReport.kt — Memory snapshot types for PageDataManager, shown in the debug memory view.
    - PageSaver.kt — Writes unsaved page edits to the database.
    - BackgroundFileWatcher.kt — Reports external changes to observed images and PDFs outside the receive folder (deprecated).
    - dbUtils.kt — The database directory, and copying images and backgrounds into it.

- editor/ — The core note-taking engine
    - canvas/ — The drawing surface and its hardware-specific logic (see `docs/raw-drawing.md`):
        - DrawCanvas.kt — The `SurfaceView` the editor draws on.
        - OnyxInputHandler.kt — The Onyx pen: its style, and what it did as a `PenTrack`.
        - AndroidPen.kt — The pen of a device without an Onyx pen: reads Android's events, and what it did as a `PenTrack`.
        - PenTouches.kt — Brings every touch of the editor to `AndroidPen`, before the gestures.
        - LiveInk.kt — Shows the strokes of `AndroidPen` while they are written.
        - StrokeCommitter.kt — Puts what a pen did into the page: strokes, erasing, lasso. The same for every pen.
        - PenTrack.kt — What a pen did from touching the screen to leaving it, without types of the Onyx SDK.
        - RawDrawingController.kt — The only owner of the canvas surface and of the pen's on/off state.
        - SurfaceWriter.kt — The only code that locks and posts the surface.
        - PenDevice.kt — The only caller of the Onyx `TouchHelper`'s raw-drawing switches and live pen style.
        - CanvasObserverRegistry.kt — The flows the canvas reacts to (ViewModel state, CanvasEventBus).
        - CanvasEventBus.kt — App-wide canvas signals (redraw, refresh, resumed/focus state).
        - QuickNavScrubs.kt — QuickNav scrubs and their page previews; each scrub has its own id (`CanvasEventBus.quickNav`).
    - drawing/ — Rendering: page drawing (pageDrawing.kt), backgrounds (backgrounds.kt), dry-stroke renderers (StrokeRenderer.kt, AppStrokeRenderer.kt, onyx/ with the Onyx pen wrappers), what a view draws its strokes and images with (ContentPainter.kt), which keeps what slow pens drew (StrokeRecorder.kt, StrokeRecording.kt) and the bitmaps of images (ImageCache.kt), where strokes have ink (InkBounds.kt), pen styles (StrokeStyleRegistry.kt, penStrokes.kt).
    - notebook/ — A notebook shown as one vertical strip (see `docs/editor-state-and-view.md`):
        - StripSession.kt — The strip a PageView shows, if any, and where the view is on it; ties the classes here together.
        - NotebookStrip.kt — The pages of a notebook that can be shown as a strip.
        - NotebookLayout.kt — Where the pages lie along the strip.
        - StripViewport.kt — The strip as a view shows it: each page's viewport and place on the screen.
        - StripMoves.kt — Where the view goes when a page is opened or turned to.
        - NearbyPages.kt — The pages near the view: holds and loads them.
        - StripPageReader.kt — Gets one page of a strip ready to draw: its preview, then its data, background, images and strokes.
        - StripRenderer.kt, StripToDraw.kt — Draws a strip: the desk, all paper, then all ink; and what a draw goes by.
        - ShownPages.kt — Which pages a view shows and where, a page by itself or a strip: what tools will ask.
    - state/ — Editor-specific state management:
        - History.kt — Makes and draws the edits of the shown page, and undoes and redoes them.
        - UndoSteps.kt — The edits that can be undone and redone, per page.
        - Clipboard.kt — Copy/Paste support for strokes and images (`ClipboardStore`).
        - SelectionState.kt — The open selection and page cuts: state only, changed by the SelectionController.
        - EditorTypes.kt — Basic editor enums (Mode, Shape).
    - ui/ — Editor-specific UI components (EditorSurface, Topbar, PageMenu, ScrollIndicator, selection bitmap and cues, Select dropdown).
        - toolbar/ — The data-driven toolbar (see `docs/toolbar-architecture.md`); model/ holds its elements, layout and pen presets.
    - utils/ — Internal editor utilities: drawing and erasing (draw.kt, eraser.kt), lasso selection (Select.kt), input conversion (handleInput.kt), pens (pen.kt), images (ImageHandler.kt), page thumbnails: reading and writing them (ThumbnailBitmaps.kt), the thumbnails' colours (ThumbnailPalette.kt) and PNG format (PalettePng.kt), e-ink refresh modes (einkHelper.kt, EpdRefreshArbiter.kt), geometry and operations.
    - EditorView.kt — The editor screen (navigation destination); creates the PageView, History and EditorControlTower.
    - EditorViewModel.kt — Editor UI state (`ToolbarUiState`) and the actions on it.
    - SelectionController.kt — Everything done to a selection: opens, moves, resizes, copies and puts it down as one undo step.
    - EditorControlTower.kt — High-level coordination of editor components; the gesture actions.
    - PageView.kt — The editor's view of the shown page: page changes, loading, and the order of scrolling, zooming and drawing.
    - ViewportController.kt — Where the view is on its page: scroll, zoom, the fit, the view's size, the pen's area.
    - ScreenBuffers.kt — The bitmaps behind the screen: the page's, a spare one, and the page as drawn last during a zoom.
    - PageToDraw.kt — What one draw of a page goes by: the page, where, and without which ink.
    - PageRenderer.kt — Draws an area of a page at a viewport, on any thread.
    - PagePreparer.kt — Gets ready what a draw needs: recordings of slow pens, the background, images.
    - OpenPage.kt — Snapshot of the page a PageView shows.
    - PageRequest.kt — A numbered page change request.
    - SheetLayout.kt — Where a page's sheet sits in the view, the opening viewport and the fit's zoom.
    - FirstPaint.kt — Draws the opening viewport while page content loads, and gives the bitmap a page opens with (QuickNav previews it).
    - PageBackground.kt — Draws a ready background and requests more detail for the live editor when needed.
    - PageLeases.kt — Leases on the pages the views show; keeps them held in PageDataManager.
    - PageViewport.kt — Scroll and zoom of a page.
    - ScreenTransform.kt — One pan and zoom sample of a two-finger gesture, applied to a viewport; the zoom bounds and snapping to the fit or 100%.

- io/ — File and bitmap I/O
    - ImportEngine.kt / ExportEngine.kt — Import (.xopp, PDF) and export (PDF, PNG, JPEG, .xopp); see `docs/import-formats.md`, `docs/export-formats.md`.
    - ExportGeometry.kt — A page's size and scale in an export, and its PDF pages.
    - XoppFile.kt, importPdf.kt, renderPdf.kt, renderFromFile.kt — Format-specific reading, writing and rendering.
    - PageContentRenderer.kt / ThumbnailGenerator.kt / ThumbnailQueue.kt — Generating visuals from page data.
    - ThumbnailKey.kt / ThumbnailFiles.kt — Thumbnail file names and their cache folder.
    - FileUtils.kt, share.kt — Generic file and sharing helpers.

- navigation/ — App-wide routing: NotableNavHost, NotableNavigator, NavigationDestination; `notable://` links (DeepLink.kt format, DeepLinkResolver finds or imports the target, DeepLinkHandler opens it); NavRequests (where to go next).

- receiver/ — PDF receiver: a computer pushes PDFs over HTTP (PdfReceiver, ReceiverRoutes), via USB or Notable's Wi-Fi Direct network (DirectGroup, GroupKeeper; experimental).

- ui/ — General application UI (Compose-based)
    - views/ — Main screen destinations (Home/library, Pages, Settings with SyncSettingsTab, Welcome, NewNotebook, bug report (LogView), SystemInformation).
    - viewmodels/ — Logic for the screens and the pop-ups that change data.
    - components/ — Reusable UI widgets (NotableApp root, QuickNav, NotebookCard, PageCard, settings tabs, EInkButton, scaled dialogs/popups).
    - dialogs/ — Modals for configuration and confirmation.
    - theme/ — App styling (Colors, Type, Shape, Theme).
    - SnackBar.kt, SnackDispatcher.kt, AppEventUiBridge.kt, SyncWorkUiBridge.kt — Snackbars (see `docs/snacks.md`).

- gestures/ — Touch gesture recognition: EditorGestureReceiver (editor finger gestures), GestureClassifier, GestureEvent, PointerTracker, GestureThresholds, GestureActions (what a gesture triggers), QuickNavGesture (app-wide three-finger swipe).

- sync/ — WebDAV synchronization (SyncOrchestrator, SyncWorker/SyncScheduler, WebDAVClient, serializers/; see `docs/webdav-sync-technical.md`).

- di/ — Dependency injection (Hilt modules: coroutine scopes and dispatchers, AppEventBus, SnackDispatcher).

- utils/ — Generic helpers (AppResult/ErrorAccumulator, permissions, debugging, timing, flow extensions, version check, drag-to-reorder in grids).

app/schemas/com.ethran.notable.data.db.AppDatabase/
- Room schema snapshots (versioned JSON files).
