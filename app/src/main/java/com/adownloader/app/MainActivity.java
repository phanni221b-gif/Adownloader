package com.adownloader.app;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.*;
import androidx.appcompat.widget.PopupMenu;
import com.adownloader.app.browser.*;
import com.adownloader.app.media.MediaDetector;
import com.adownloader.app.ui.*;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;
import org.mozilla.geckoview.GeckoView;

/** UI shell only. Navigation, detection and downloading retain the verified v0.4 engines. */
public final class MainActivity extends AppCompatActivity
    implements BrowserSessionManager.Listener, MediaDetector.Listener {
  private BrowserSessionManager browser;
  private BrowserDataStore browserData;
  private BrowserToolsController browserTools;
  private FoldLayoutController folds;
  private MediaExtensionManager mediaExtension;
  private PopupController popups;
  private MediaDetector detector;
  private RecordsController records;
  private SettingsController settings;
  private MediaSheetController mediaSheet;
  private PageCollector pageCollector;
  private GeckoView geckoView;
  private View root;
  private EditText address;
  private ImageButton back, forward;
  private MaterialButton media;
  private LinearProgressIndicator progress;
  private String currentUrl = "https://www.google.com";
  private boolean initialLoaded, canBack, canForward, dark, started;
  private float shellDensity, shellFontScale;
  private int selected = R.id.nav_browser, pageProgress = 100, mediaCount;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private boolean detectionNoticePending, refreshNoticeVisible;
  private final java.util.LinkedHashSet<String> refreshOffers = new java.util.LinkedHashSet<>();
  private com.adownloader.app.batch.PageResolver pageResolver;
  private androidx.activity.result.ActivityResultLauncher<String[]> importLauncher;
  private androidx.activity.result.ActivityResultLauncher<Uri> folderLauncher;
  private androidx.activity.result.ActivityResultLauncher<String[]> videoAccessLauncher;
  private Runnable videoAccessGranted, videoAccessDenied;
  private androidx.activity.result.ActivityResultLauncher<String[]> anyFileLauncher;
  private java.util.function.Consumer<java.util.List<Uri>> anyFileCallback;
  private java.util.function.Consumer<Uri> folderCallback;

  @Override
  protected void onCreate(Bundle state) {
    getDelegate().setLocalNightMode(SettingsController.theme(this));
    super.onCreate(state);
    // Registered before the activity starts, as Android requires.
    importLauncher =
        registerForActivityResult(
            new androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
            uris -> {
              if (uris == null || uris.isEmpty()) return;
              com.adownloader.app.tasks.TaskManager.get(this)
                  .execute(
                      () -> {
                        int added = com.adownloader.app.ui.MergeWorkspace.addPicked(getApplicationContext(), uris);
                        runOnUiThread(
                            () -> {
                              if (isDestroyed()) return;
                              notice(added > 0 ? "영상 " + added + "개를 작업 공간에 추가했습니다." : "이미 추가된 영상입니다.");
                              if (records != null) records.refresh(true);
                            });
                      });
            });
    folderLauncher =
        registerForActivityResult(
            new androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(),
            uri -> {
              java.util.function.Consumer<Uri> callback = folderCallback;
              folderCallback = null;
              if (uri != null)
                try {
                  getContentResolver()
                      .takePersistableUriPermission(
                          uri,
                          Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (SecurityException notPersistable) {
                  // Usable for this session; a later merge to it may need the folder chosen again.
                }
              if (callback != null) callback.accept(uri);
            });
    anyFileLauncher =
        registerForActivityResult(
            new androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
            uris -> {
              java.util.function.Consumer<java.util.List<Uri>> callback = anyFileCallback;
              anyFileCallback = null;
              if (uris == null || uris.isEmpty() || callback == null) return;
              for (Uri uri : uris)
                try {
                  getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException notPersistable) {
                  // Readable while the app runs.
                }
              callback.accept(uris);
            });
    videoAccessLauncher =
        registerForActivityResult(
            new androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
            result -> {
              Runnable next = hasVideoAccess() ? videoAccessGranted : videoAccessDenied;
              videoAccessGranted = videoAccessDenied = null;
              if (next != null && !isDestroyed()) next.run();
            });
    getWindow().setDecorFitsSystemWindows(false);
    geckoView = new GeckoView(this);
    if (state != null) selected = state.getInt("selected", R.id.nav_browser);
    bindShell();
    browser = new BrowserSessionManager(this, geckoView, this);
    detector = browser.getDetector();
    browserData = new BrowserDataStore(this);
    browserTools = new BrowserToolsController(this, browser, browserData, () -> currentUrl);
    popups = new PopupController(this, browser::load);
    mediaExtension =
        new MediaExtensionManager(
            this,
            browser.getRuntime(),
            browser,
            new MediaExtensionManager.StatusListener() {
              @Override
              public void onExtensionReady() {
                runOnUiThread(
                    () -> {
                      loadInitialPage();
                      if (pageResolver != null) pageResolver.wake();
                    });
              }

              @Override
              public void onExtensionError(String message) {
                runOnUiThread(
                    () -> {
                      loadInitialPage();
                      notice("영상 감지를 준비하지 못했습니다. 앱을 다시 열어 주세요.");
                    });
              }
            });
    pageResolver =
        new com.adownloader.app.batch.PageResolver(
            this,
            browser, mediaExtension, com.adownloader.app.tasks.TaskManager.get(this));
    mediaExtension.install();
    folds =
        new FoldLayoutController(
            this,
            () -> {
              if (records != null) records.resize();
            });
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                if (selected != R.id.nav_browser) {
                  selectPage(R.id.nav_browser);
                  return;
                }
                if (browser != null && browser.canGoBack()) browser.goBack();
                else if (browser != null && browser.tabs().size() > 1) {
                  // No earlier page left: going back would close the whole tab, so ask first.
                  org.mozilla.geckoview.GeckoSession session = browser.getSession();
                  com.adownloader.app.ui.UiSheets.action(
                      MainActivity.this,
                      R.drawable.ic_close,
                      "이 탭을 닫을까요?",
                      "이 탭에는 돌아갈 이전 페이지가 없습니다. 닫으면 탭이 목록에서 사라집니다.",
                      "취소",
                      "탭 닫기",
                      () -> {
                        if (browser == null) return;
                        for (int i = 0; i < browser.tabs().size(); i++)
                          if (browser.tabs().get(i).session == session) {
                            browser.closeTab(i);
                            break;
                          }
                      },
                      null,
                      null);
                } else finish();
              }
            });
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 50);
  }

  private void loadInitialPage() {
    if (initialLoaded || isDestroyed()) return;
    initialLoaded = true;
    Uri incoming = getIntent().getData();
    if (incoming != null
        && ("https".equals(incoming.getScheme()) || "http".equals(incoming.getScheme()))) {
      // Opened with a link: that page alone (nothing to restore), saved like any other tab.
      tabsReady = true;
      currentUrl = incoming.toString();
      browser.load(currentUrl);
      return;
    }
    browserData.load(
        saved -> {
          if (isDestroyed()) return;
          if (!browser.restoreTabs(saved.optJSONObject("tabs"))) {
            currentUrl = saved.optString("url", "https://www.google.com");
            if (!browser.restore(saved.optString("session", null))) browser.load(currentUrl);
          }
          tabsReady = true;
        });
  }

  /** True once the saved tabs were restored: only then may the open tabs be saved over them. */
  private boolean tabsReady;

  private final Runnable saveTabsSoon =
      () -> {
        if (tabsReady && browser != null && browserData != null && !isDestroyed())
          browserData.saveTabs(browser.snapshotTabs(true));
      };

  /** Saves the open tabs shortly after they change, so an update or a killed app keeps them. */
  private void scheduleTabSave() {
    if (!tabsReady) return;
    handler.removeCallbacks(saveTabsSoon);
    handler.postDelayed(saveTabsSoon, 1_500);
  }

  private void bindShell() {
    if (records != null) records.close();
    if (browserTools != null) {
      browserTools.close();
      browserTools = new BrowserToolsController(this, browser, browserData, () -> currentUrl);
    }
    if (mediaSheet != null) mediaSheet.close();
    if (geckoView.getParent() instanceof android.view.ViewGroup)
      ((android.view.ViewGroup) geckoView.getParent()).removeView(geckoView);
    setContentView(R.layout.activity_main);
    root = findViewById(R.id.app_root);
    dark =
        (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    shellDensity = getResources().getDisplayMetrics().density;
    shellFontScale = getResources().getConfiguration().fontScale;
    getWindow()
        .getInsetsController()
        .setSystemBarsAppearance(
            dark
                ? 0
                : WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    ((FrameLayout) findViewById(R.id.gecko_host))
        .addView(geckoView, new FrameLayout.LayoutParams(-1, -1));
    root.setOnApplyWindowInsetsListener(
        (view, insets) -> {
          android.graphics.Insets bars =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
          boolean keyboard = insets.isVisible(WindowInsets.Type.ime());
          view.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
          findViewById(R.id.main_navigation).setVisibility(keyboard ? View.GONE : View.VISIBLE);
          return WindowInsets.CONSUMED;
        });
    address = findViewById(R.id.address_bar);
    address.setText(displayUrl(currentUrl));
    address.setOnFocusChangeListener(
        (view, editing) -> {
          // Native address editing owns input until the user submits or touches the page.
          // A resized Gecko surface must not take focus back while the IME is opening.
          geckoView.setFocusable(!editing);
          geckoView.setFocusableInTouchMode(!editing);
          // Browsing shows a short host/path; editing shows the full address, selected.
          if (editing) {
            address.setText(currentUrl.equals("about:blank") ? "" : currentUrl);
            address.selectAll();
          } else address.setText(displayUrl(currentUrl));
        });
    geckoView.setOnTouchListener(
        (view, event) -> {
          if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            geckoView.setFocusable(true);
            geckoView.setFocusableInTouchMode(true);
            address.clearFocus();
          }
          return false;
        });
    address.setOnEditorActionListener(
        (view, action, event) -> {
          boolean enter =
              event != null
                  && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                      || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER);
          // TextView dispatches both key edges with the configured IME action: submit only once.
          if (enter && event.getAction() == KeyEvent.ACTION_DOWN) return true;
          if ((enter && event.getAction() == KeyEvent.ACTION_UP) || event == null) {
            submitAddress();
            return true;
          }
          return false;
        });
    back = findViewById(R.id.browser_back);
    forward = findViewById(R.id.browser_forward);
    back.setEnabled(canBack);
    forward.setEnabled(canForward);
    back.setOnClickListener(v -> browser.goBack());
    forward.setOnClickListener(v -> browser.goForward());
    updateToolbarWidth();
    findViewById(R.id.browser_refresh).setOnClickListener(v -> browser.reload());
    findViewById(R.id.browser_tabs).setOnClickListener(v -> browserTools.showTabs());
    onTabsChanged();
    findViewById(R.id.browser_menu)
        .setOnClickListener(
            v -> {
              PopupMenu menu = new PopupMenu(this, v);
              menu.inflate(R.menu.browser_menu);
              // On compact widths the toolbar has no back/forward buttons (system back covers
              // back); forward lives here instead.
              MenuItem forwardItem = menu.getMenu().findItem(R.id.menu_forward);
              forwardItem.setVisible(compactToolbar());
              forwardItem.setEnabled(canForward);
              if (browserTools != null) browserTools.addMenu(menu);
              menu.getMenu().add(0, R.id.menu_batch_pages, 90, "여러 페이지 일괄 다운로드");
              menu.setOnMenuItemClickListener(
                  item -> {
                    int id = item.getItemId();
                    if (browserTools != null && browserTools.handle(id)) return true;
                    if (id == R.id.menu_batch_pages) {
                      if (PageCollector.isOpen()) pageCollector.close();
                      else pageCollector.open();
                      return true;
                    }
                    if (id == R.id.menu_home) browser.load("https://www.google.com");
                    else if (id == R.id.menu_forward) browser.goForward();
                    else if (id == R.id.menu_clear_media) detector.reset();
                    else selectPage(R.id.nav_settings);
                    return true;
                  });
              menu.show();
            });
    media = findViewById(R.id.media_action);
    updateMediaBadge();
    media.setOnClickListener(v -> mediaSheet.show(detector.snapshot()));
    progress = findViewById(R.id.page_progress);
    progress.setProgressCompat(pageProgress, false);
    progress.setVisibility(pageProgress >= 100 ? View.INVISIBLE : View.VISIBLE);
    records = new RecordsController(this);
    settings = new SettingsController(this);
    mediaSheet =
        new MediaSheetController(
            this,
            new MediaSheetController.Downloader() {
              @Override
              public void start(MediaCandidate candidate) {
                startDownload(candidate);
              }

              @Override
              public void batch(java.util.List<MediaCandidate> items, java.util.List<String> labels) {
                startBatch(items, labels);
              }

              @Override
              public void capture() {
                if (browserTools != null) browserTools.enqueueCapture();
              }

              @Override
              public boolean collecting() {
                return PageCollector.isOpen();
              }

              @Override
              public void collect(MediaCandidate item, String title) {
                // The entry's latest request context, exactly as its own download button uses.
                MediaCandidate current = detector.latest(item.getIdentityKey());
                pageCollector.addVideo(detector.forDownload(current == null ? item : current), title);
              }
            },
            new MediaSheetController.Page() {
              @Override
              public java.util.List<MediaCandidate> candidates() {
                return detector == null ? java.util.List.of() : detector.snapshot();
              }

              @Override
              public int rescan() {
                return mediaExtension == null ? 0 : mediaExtension.rescan(browser.getSession());
              }

              @Override
              public void reload() {
                browser.reload();
              }

              @Override
              public boolean loading() {
                return browser.isLoading();
              }

              @Override
              public int progress() {
                return browser.progress();
              }

              @Override
              public boolean pagePlayed() {
                var metrics = detector == null ? null : detector.detectionDiagnostics;
                return metrics != null && metrics.optInt("playbackObserved") > 0;
              }
            });
    BottomNavigationView navigation = findViewById(R.id.main_navigation);
    navigation.setOnItemSelectedListener(
        item -> {
          showPage(item.getItemId());
          return true;
        });
    navigation.setSelectedItemId(selected);
    showPage(selected);
    pageCollector =
        new PageCollector(
            this,
            new PageCollector.Host() {
              @Override
              public String url() {
                return currentUrl;
              }

              @Override
              public String title() {
                String title = browser.getTitle();
                return title == null ? "" : title;
              }

              @Override
              public void openMediaList() {
                mediaSheet.show(detector.snapshot());
              }

              @Override
              public MediaCandidate mainVideo() {
                if (detector == null) return null;
                MediaCandidate chosen =
                    com.adownloader.app.batch.PageResolver.choose(detector.snapshot());
                if (chosen == null) return null;
                MediaCandidate latest = detector.latest(chosen.getIdentityKey());
                return detector.forDownload(latest == null ? chosen : latest);
              }

              @Override
              public java.util.List<MediaCandidate> detected() {
                return detector == null ? java.util.List.of() : detector.snapshot();
              }

              @Override
              public void notice(String text) {
                MainActivity.this.notice(text);
              }
            });
    root.requestApplyInsets();
    if (folds != null) folds.refresh();
  }

  private boolean compactToolbar() {
    return getResources().getConfiguration().screenWidthDp < 600;
  }

  /** Phones get the address field the space of back/forward; folds and tablets keep them. */
  private void updateToolbarWidth() {
    if (back == null) return;
    int visibility = compactToolbar() ? View.GONE : View.VISIBLE;
    back.setVisibility(visibility);
    forward.setVisibility(visibility);
  }

  /** Short form for the idle address bar: no https:// or www., no trailing slash. */
  static String displayUrl(String url) {
    if (url == null || url.isEmpty() || url.equals("about:blank")) return "";
    String value = url;
    if (value.startsWith("https://")) value = value.substring(8);
    if (value.startsWith("www.")) value = value.substring(4);
    if (value.endsWith("/") && value.indexOf('/') == value.length() - 1)
      value = value.substring(0, value.length() - 1);
    return value;
  }

  private void navigate(String raw) {
    String value = raw == null ? "" : raw.trim();
    if (value.isEmpty()) return;
    if (!(value.startsWith("https://") || value.startsWith("http://")))
      value =
          !value.contains(" ") && value.contains(".")
              ? "https://" + value
              : "https://www.google.com/search?q=" + Uri.encode(value);
    browser.load(value);
  }

  private void submitAddress() {
    String input = address.getText().toString();
    address.clearFocus();
    geckoView.requestFocus();
    ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
        .hideSoftInputFromWindow(address.getWindowToken(), 0);
    if (input.trim().isEmpty()) address.setText(displayUrl(currentUrl));
    else navigate(input);
  }

  @Override
  public boolean dispatchKeyEvent(KeyEvent event) {
    if (address != null
        && address.hasFocus()
        && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
            || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
      if (event.getAction() == KeyEvent.ACTION_UP) submitAddress();
      return true;
    }
    return super.dispatchKeyEvent(event);
  }

  private void selectPage(int id) {
    ((BottomNavigationView) findViewById(R.id.main_navigation)).setSelectedItemId(id);
  }

  private void showPage(int id) {
    selected = id;
    findViewById(R.id.browser_page)
        .setVisibility(id == R.id.nav_browser ? View.VISIBLE : View.GONE);
    findViewById(R.id.downloads_page)
        .setVisibility(id == R.id.nav_downloads ? View.VISIBLE : View.GONE);
    findViewById(R.id.library_page)
        .setVisibility(id == R.id.nav_library ? View.VISIBLE : View.GONE);
    findViewById(R.id.settings_page)
        .setVisibility(id == R.id.nav_settings ? View.VISIBLE : View.GONE);
    if (browser != null) {
      browser.setAppForeground(started);
      browser.setActive(started && id == R.id.nav_browser);
    }
    if (id == R.id.nav_downloads || id == R.id.nav_library) records.refresh(false);
    if (id == R.id.nav_settings) settings.refresh();
  }

  private void startDownload(MediaCandidate item) {
    MediaCandidate current = detector.latest(item.getIdentityKey());
    MediaCandidate selected = detector.forDownload(current == null ? item : current);
    com.adownloader.app.jobs.DownloadJobs.get(this)
        .enqueue(
            selected,
            id -> {
              if (isDestroyed()) return;
              Snackbar.make(
                      root,
                      id > 0
                          ? "다운로드를 시작했습니다."
                          : "다운로드를 시작하지 못했습니다. 보호된 영상이거나 저장 공간이 부족할 수 있습니다.",
                      Snackbar.LENGTH_SHORT)
                  .setAnchorView(findViewById(R.id.main_navigation))
                  .setAction("보기", v -> selectPage(R.id.nav_downloads))
                  .show();
            });
  }

  /** Several videos of the current page: opens the batch setup with their latest request context. */
  private void startBatch(java.util.List<MediaCandidate> items, java.util.List<String> labels) {
    java.util.List<BatchSheet.Source> sources = new java.util.ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
      MediaCandidate item = items.get(i);
      MediaCandidate current = detector.latest(item.getIdentityKey());
      MediaCandidate ready = detector.forDownload(current == null ? item : current);
      sources.add(new BatchSheet.Source(labels.get(i), ready, ready.getPageUrl(), Uri.parse(ready.getUrl()).getHost()));
    }
    String title = browser.getTitle();
    BatchSheet.show(this, title == null || title.isBlank() ? "일괄 다운로드" : title, sources, this::notice);
  }

  /** Merge workspace → add videos from the device (system picker; read permission is persisted). */
  public void importVideos() {
    try {
      importLauncher.launch(new String[] {"video/*"});
    } catch (RuntimeException unavailable) {
      notice("파일 선택 화면을 열 수 없습니다.");
    }
  }

  /** The system file picker for any file type (a broken video may not be typed as video). */
  public void pickAnyFiles(java.util.function.Consumer<java.util.List<Uri>> picked) {
    anyFileCallback = picked;
    try {
      anyFileLauncher.launch(new String[] {"video/*", "application/octet-stream", "*/*"});
    } catch (RuntimeException unavailable) {
      anyFileCallback = null;
      notice("파일 선택 화면을 열 수 없습니다.");
    }
  }

  /** Whether the device's videos can be listed (all of them, or those the user allowed). */
  public boolean hasVideoAccess() {
    if (Build.VERSION.SDK_INT >= 34
        && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
      return true;
    String full = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_VIDEO : Manifest.permission.READ_EXTERNAL_STORAGE;
    return checkSelfPermission(full) == PackageManager.PERMISSION_GRANTED;
  }

  /** Asks for video access when needed; then runs {@code granted} or {@code denied}. */
  public void requestVideoAccess(Runnable granted, Runnable denied) {
    if (hasVideoAccess()) {
      granted.run();
      return;
    }
    videoAccessGranted = granted;
    videoAccessDenied = denied;
    String[] ask =
        Build.VERSION.SDK_INT >= 34
            ? new String[] {Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}
            : Build.VERSION.SDK_INT >= 33
                ? new String[] {Manifest.permission.READ_MEDIA_VIDEO}
                : new String[] {Manifest.permission.READ_EXTERNAL_STORAGE};
    try {
      videoAccessLauncher.launch(ask);
    } catch (RuntimeException unavailable) {
      videoAccessGranted = videoAccessDenied = null;
      denied.run();
    }
  }

  /** Merge → choose another destination folder (system folder picker). */
  public void pickFolder(java.util.function.Consumer<Uri> picked) {
    folderCallback = picked;
    try {
      folderLauncher.launch(null);
    } catch (RuntimeException unavailable) {
      folderCallback = null;
      notice("폴더 선택 화면을 열 수 없습니다.");
    }
  }

  /** Opens the page of a play-while-saving entry (its failed row's "페이지 열기"). */
  public void openCapturePage(long item) {
    var tasks = com.adownloader.app.tasks.TaskManager.get(this);
    tasks.execute(
        () -> {
          String url = tasks.store.secret(item).optString("page");
          runOnUiThread(
              () -> {
                if (isDestroyed()) return;
                if (url.isEmpty()) {
                  notice("이전 주소를 복원할 수 없습니다. 사이트에서 영상을 다시 열어 주세요.");
                  return;
                }
                selectPage(R.id.nav_browser);
                if (initialLoaded) browser.load(url);
                else {
                  currentUrl = url;
                  getIntent().setData(Uri.parse(url));
                }
              });
        });
  }

  public void openJobPage(long id) {
    refreshOffers.clear();
    com.adownloader.app.jobs.DownloadJobs.get(this)
        .openPage(
            id,
            url -> {
              if (isDestroyed()) return;
              if (url == null) {
                notice("이전 주소를 복원할 수 없습니다. 사이트에서 영상을 다시 열어 주세요.");
                return;
              }
              selectPage(R.id.nav_browser);
              if (initialLoaded) browser.load(url);
              else {
                currentUrl = url;
                getIntent().setData(Uri.parse(url));
              }
            });
  }

  private void handleJobIntent() {
    if (LinkReceiverActivity.ACTION_OPEN_URL.equals(getIntent().getAction())
        && getIntent().getData() != null) {
      String url = getIntent().getData().toString();
      getIntent().setAction(Intent.ACTION_MAIN);
      selectPage(R.id.nav_browser);
      // Before the first page loads, loadInitialPage() opens the intent's data itself.
      if (initialLoaded && browser != null && !browser.newTab(url)) browser.load(url);
      return;
    }
    if ("OPEN_DOWNLOADS".equals(getIntent().getAction())) {
      getIntent().setAction(Intent.ACTION_MAIN);
      selectPage(R.id.nav_downloads);
      return;
    }
    if ("RESUME_JOB".equals(getIntent().getAction())
        || "OPEN_JOB_PAGE".equals(getIntent().getAction())) {
      long id = getIntent().getLongExtra("job", -1);
      getIntent().removeExtra("job");
      if (id > 0) {
        if ("OPEN_JOB_PAGE".equals(getIntent().getAction())) openJobPage(id);
        else {
          com.adownloader.app.jobs.DownloadJobs.get(this).action(id, "RESUME", null);
          selectPage(R.id.nav_downloads);
        }
      }
    }
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    handleJobIntent();
  }

  private void updateMediaBadge() {
    media.setText(mediaCount == 0 ? "" : Integer.toString(mediaCount));
    media.setContentDescription(mediaCount == 0 ? "감지된 미디어" : "감지된 미디어 " + mediaCount + "개");
  }

  @Override
  public void onTabsChanged() {
    runOnUiThread(
        () -> {
          if (browser == null || isDestroyed()) return;
          TextView counter = findViewById(R.id.browser_tabs);
          if (counter != null) {
            counter.setText(Integer.toString(browser.tabs().size()));
            counter.setContentDescription("열린 탭 " + browser.tabs().size() + "개");
          }
          if (browserTools != null) browserTools.onTabsChanged();
          scheduleTabSave();
        });
  }

  private void notice(String text) {
    if (root != null && !isDestroyed())
      Snackbar.make(root, text, Snackbar.LENGTH_SHORT)
          .setAnchorView(
              findViewById(selected == R.id.nav_browser ? R.id.media_action : R.id.main_navigation))
          .show();
  }

  @Override
  public void onTabSelected(MediaDetector selectedDetector, String url) {
    detector = selectedDetector;
    currentUrl = url;
    mediaCount = detector.snapshot().size();
    if (media != null) updateMediaBadge();
    if (started && selected == R.id.nav_browser)
      for (MediaCandidate item : detector.snapshot()) offerRefreshedMedia(item);
  }

  @Override
  public void onContextLink(String url) {
    if (browserTools != null) browserTools.link(url);
  }

  @Override
  public void onPageFinished(String url, String title) {
    if (browserData != null) browserData.remember(url, title, false);
    runOnUiThread(this::scheduleTabSave);
  }

  @Override
  public void onLocationChanged(String url) {
    runOnUiThread(
        () -> {
          if (detector != null
              && !Uri.parse(currentUrl)
                  .buildUpon()
                  .fragment(null)
                  .build()
                  .equals(Uri.parse(url).buildUpon().fragment(null).build())) detector.reset();
          currentUrl = url;
          if (!address.hasFocus()) address.setText(displayUrl(url));
        });
  }

  @Override
  public void onNavigationStateChanged(boolean canBack, boolean canForward) {
    this.canBack = canBack;
    this.canForward = canForward;
    runOnUiThread(
        () -> {
          back.setEnabled(canBack);
          forward.setEnabled(canForward);
        });
  }

  @Override
  public void onPageProgress(int value) {
    pageProgress = value;
    runOnUiThread(
        () -> {
          progress.setProgressCompat(value, true);
          progress.setVisibility(value >= 100 ? View.INVISIBLE : View.VISIBLE);
          if (mediaSheet != null) mediaSheet.refreshStatus();
        });
  }

  @Override
  public void onPageLoading(boolean loading) {
    runOnUiThread(
        () -> {
          if (mediaSheet != null && !isDestroyed()) mediaSheet.pageLoading(loading);
        });
  }

  @Override
  public void onPopupRequested(String url) {
    runOnUiThread(() -> popups.onPopupRequested(url, currentUrl));
  }

  @Override
  public void onBrowserCrashed() {
    DeviceDiagnostics.browserCrash(this);
    runOnUiThread(
        () ->
            UiSheets.action(
                this,
                R.drawable.ic_browser,
                "페이지가 종료되었습니다",
                "새 세션에서 현재 페이지를 다시 열 수 있습니다.",
                "닫기",
                "다시 열기",
                () -> browser.recover(currentUrl),
                null,
                null));
  }

  @Override
  public void onCandidateAdded(MediaCandidate item, int count) {
    if (isDestroyed() || isFinishing()) return;
    runOnUiThread(
        () -> {
          boolean first = mediaCount == 0 && count > 0;
          mediaCount = count;
          updateMediaBadge();
          if (mediaSheet != null) mediaSheet.update(detector.snapshot());
          if (item != null) offerRefreshedMedia(item);
          if (item != null && pageCollector != null) pageCollector.videoDetected();
          if (first && !detectionNoticePending) {
            detectionNoticePending = true;
            handler.postDelayed(
                () -> {
                  detectionNoticePending = false;
                  if (mediaCount > 0 && selected == R.id.nav_browser && !refreshNoticeVisible)
                    notice("동영상 " + mediaCount + "개 감지됨");
                },
                700);
          }
        });
  }

  private void offerRefreshedMedia(MediaCandidate candidate) {
    java.lang.ref.WeakReference<MainActivity> weak = new java.lang.ref.WeakReference<>(this);
    String identity = candidate.getIdentityKey();
    com.adownloader.app.jobs.DownloadJobs.get(this)
        .offerRefresh(
            candidate,
            id -> {
              MainActivity activity = weak.get();
              if (activity == null
                  || activity.isDestroyed()
                  || !activity.started
                  || activity.selected != R.id.nav_browser) return;
              MediaCandidate latest = activity.detector.latest(identity);
              if (latest == null) return;
              String fingerprint =
                  id
                      + "|"
                      + com.adownloader.app.media.MediaIdentity.hash(
                          latest.getUrl() + "|" + new java.util.TreeMap<>(latest.getHeaders()));
              if (!activity.refreshOffers.add(fingerprint)) return;
              while (activity.refreshOffers.size() > 64)
                activity.refreshOffers.remove(activity.refreshOffers.iterator().next());
              activity.refreshNoticeVisible = true;
              Snackbar.make(activity.root, "중단된 다운로드에 새 주소를 연결할 수 있습니다.", Snackbar.LENGTH_LONG)
                  .setAnchorView(activity.findViewById(R.id.media_action))
                  .setAction(
                      "새 주소 연결",
                      view -> {
                        MediaCandidate current = activity.detector.latest(identity);
                        if (current == null) return;
                        UiSheets.action(
                            activity,
                            R.drawable.ic_download,
                            "새 주소로 이어서 진행",
                            "같은 영상인지 확인한 뒤 재개합니다. 영상 구성이 다르면 다시 받으며, 낮은 화질로는 자동 변경하지 않습니다.",
                            "취소",
                            "연결하고 재개",
                            () ->
                                com.adownloader.app.jobs.DownloadJobs.get(activity)
                                    .refresh(
                                        id,
                                        activity.detector.forDownload(current),
                                        message -> {
                                          MainActivity owner = weak.get();
                                          if (owner != null && !owner.isDestroyed())
                                            owner.notice(message);
                                        }),
                            null,
                            null);
                      })
                  .addCallback(
                      new Snackbar.Callback() {
                        @Override
                        public void onDismissed(Snackbar bar, int event) {
                          MainActivity owner = weak.get();
                          if (owner != null) owner.refreshNoticeVisible = false;
                        }
                      })
                  .show();
            });
  }

  @Override
  public void onConfigurationChanged(Configuration config) {
    super.onConfigurationChanged(config);
    boolean now =
        (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
    if (root != null
        && (now != dark
            || shellDensity != getResources().getDisplayMetrics().density
            || shellFontScale != getResources().getConfiguration().fontScale)) bindShell();
    else if (records != null) {
      records.resize();
      updateToolbarWidth();
      root.requestApplyInsets();
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    state.putInt("selected", selected);
    super.onSaveInstanceState(state);
  }

  @Override
  protected void onResume() {
    super.onResume();
    handleJobIntent();
    com.adownloader.app.jobs.DownloadJobs.get(this).resumeQueued();
    com.adownloader.app.tasks.TaskManager.get(this).resumeFromForeground();
    started = true;
    if (browser != null) {
      browser.setAppForeground(true);
      browser.setActive(selected == R.id.nav_browser);
    }
    if (records != null) records.refresh(false);
    if (settings != null) settings.refresh();
  }

  @Override
  protected void onPause() {
    started = false;
    if (browser != null) {
      browser.setAppForeground(false);
      browser.setActive(false);
      if (tabsReady) browserData.saveTabs(browser.snapshotTabs(true));
    }
    super.onPause();
  }

  public org.json.JSONObject mediaDetectionDiagnostics() {
    org.json.JSONObject out = new org.json.JSONObject();
    try {
      if (detector != null && detector.detectionDiagnostics != null)
        for (String key :
            java.util.List.of(
                "playbackObserved",
                "videoElements",
                "blobPlayers",
                "mediaSegments",
                "fmp4",
                "suspectRequests",
                "filteredResponses",
                "hlsCandidates",
                "dashCandidates",
                "activeDeepFrames",
                "playerFrames",
                "filterSupported"))
          if (detector.detectionDiagnostics.has(key))
            out.put(key, detector.detectionDiagnostics.get(key));
    } catch (Exception ignored) {
    }
    return out;
  }

  @Override
  protected void onDestroy() {
    if (tabsReady && isFinishing() && !isChangingConfigurations() && browser != null && browserData != null)
      browserData.saveTabs(browser.snapshotTabs(true));
    handler.removeCallbacksAndMessages(null);
    if (records != null) records.close();
    if (mediaSheet != null) mediaSheet.close();
    UiSheets.close(this);
    if (folds != null) folds.close();
    if (popups != null) popups.close();
    if (pageResolver != null) pageResolver.close();
    if (mediaExtension != null) mediaExtension.close();
    if (browser != null) browser.close();
    if (browserTools != null) browserTools.close();
    if (browserData != null) browserData.close();
    super.onDestroy();
  }
}
