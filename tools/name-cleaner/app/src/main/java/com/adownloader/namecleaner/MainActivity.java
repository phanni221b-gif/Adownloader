package com.adownloader.namecleaner;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.SparseBooleanArray;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
  private static final String PREF_FOLDER = "folder";
  private static final String DEFAULT_FOLDER = "Movies/Adownloader";

  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private final Handler main = new Handler(Looper.getMainLooper());

  private File dir;
  private boolean askedPermission;
  private final List<String> names = new ArrayList<>();
  private List<NamePlan.Item> plan = new ArrayList<>();

  private EditText folderInput;
  private Button permissionButton;
  private TextView summary;
  private RadioButton autoMode;
  private EditText prefixInput;
  private ListView list;
  private Button renameButton;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    buildUi();
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (Environment.isExternalStorageManager()) {
      permissionButton.setVisibility(View.GONE);
      if (dir == null) load();
    } else {
      permissionButton.setVisibility(View.VISIBLE);
      summary.setText("처음 한 번만 '모든 파일 접근'을 허용해 주세요.");
      if (!askedPermission) {
        askedPermission = true;
        requestAllFiles();
      }
    }
  }

  private void requestAllFiles() {
    try {
      startActivity(
          new Intent(
              Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
              Uri.parse("package:" + getPackageName())));
    } catch (Exception e) {
      startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
    }
  }

  private int dp(int v) {
    return Math.round(v * getResources().getDisplayMetrics().density);
  }

  private void buildUi() {
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    int pad = dp(16);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          Insets bars =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
          v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
          return WindowInsets.CONSUMED;
        });

    TextView title = new TextView(this);
    title.setText("파일 이름 앞 사이트명 지우기");
    title.setTextSize(20);
    root.addView(title);

    permissionButton = new Button(this);
    permissionButton.setText("모든 파일 접근 허용하기");
    permissionButton.setOnClickListener(v -> requestAllFiles());
    permissionButton.setVisibility(View.GONE);
    root.addView(permissionButton);

    LinearLayout folderRow = new LinearLayout(this);
    folderRow.setOrientation(LinearLayout.HORIZONTAL);
    folderInput = new EditText(this);
    folderInput.setSingleLine(true);
    folderInput.setHint("폴더 (내장 저장공간 기준)");
    folderInput.setText(getPreferences(MODE_PRIVATE).getString(PREF_FOLDER, DEFAULT_FOLDER));
    folderRow.addView(
        folderInput, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
    Button open = new Button(this);
    open.setText("불러오기");
    open.setOnClickListener(v -> load());
    folderRow.addView(open);
    root.addView(folderRow);

    RadioGroup modes = new RadioGroup(this);
    autoMode = new RadioButton(this);
    autoMode.setId(View.generateViewId());
    autoMode.setText("자동: 처음 나오는 \" - \" 앞부분 지우기");
    RadioButton custom = new RadioButton(this);
    custom.setId(View.generateViewId());
    custom.setText("직접 입력한 글자 지우기 (위치 상관없이)");
    modes.addView(autoMode);
    modes.addView(custom);
    autoMode.setChecked(true);
    root.addView(modes);

    prefixInput = new EditText(this);
    prefixInput.setHint("지울 글자, 예: 네이버카페 - ");
    prefixInput.setSingleLine(true);
    prefixInput.setEnabled(false);
    root.addView(prefixInput);

    modes.setOnCheckedChangeListener(
        (g, id) -> {
          prefixInput.setEnabled(id != autoMode.getId());
          refreshPlan();
        });
    prefixInput.addTextChangedListener(
        new TextWatcher() {
          @Override
          public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

          @Override
          public void onTextChanged(CharSequence s, int a, int b, int c) {}

          @Override
          public void afterTextChanged(Editable s) {
            refreshPlan();
          }
        });

    summary = new TextView(this);
    summary.setPadding(0, dp(8), 0, dp(8));
    root.addView(summary);

    list = new ListView(this);
    list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
    root.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

    renameButton = new Button(this);
    renameButton.setText("체크한 파일 이름 바꾸기");
    renameButton.setEnabled(false);
    renameButton.setOnClickListener(v -> confirmRename());
    root.addView(renameButton);

    setContentView(root);
  }

  private void load() {
    if (!Environment.isExternalStorageManager()) return;
    String rel = folderInput.getText().toString().trim().replaceAll("^/+|/+$", "");
    getPreferences(MODE_PRIVATE).edit().putString(PREF_FOLDER, rel).apply();
    File d = new File(Environment.getExternalStorageDirectory(), rel);
    dir = d;
    summary.setText("파일 목록을 읽는 중…");
    io.execute(
        () -> {
          List<String> found = new ArrayList<>();
          File[] files = d.listFiles();
          if (files != null) {
            for (File f : files) {
              // Skip folders and hidden files such as MediaStore's ".pending-" placeholders.
              if (f.isFile() && !f.getName().startsWith(".")) found.add(f.getName());
            }
          }
          found.sort(String.CASE_INSENSITIVE_ORDER);
          main.post(
              () -> {
                if (dir != d) return;
                names.clear();
                names.addAll(found);
                if (files == null) {
                  summary.setText("폴더를 찾지 못했습니다: " + d.getPath());
                  plan = new ArrayList<>();
                  showPlan();
                } else {
                  refreshPlan();
                }
              });
        });
  }

  private String customPrefix() {
    if (autoMode.isChecked()) return null;
    return prefixInput.getText().toString();
  }

  private void refreshPlan() {
    if (dir == null) return;
    String custom = customPrefix();
    if (custom != null && custom.isEmpty()) {
      plan = new ArrayList<>();
      showPlan();
      summary.setText("지울 글자를 입력하세요. 파일 " + names.size() + "개");
      return;
    }
    plan = NamePlan.plan(names, custom);
    showPlan();
    StringBuilder s = new StringBuilder();
    s.append("파일 ").append(names.size()).append("개 중 ").append(plan.size()).append("개 변경 예정");
    if (!plan.isEmpty()) {
      s.append("\n지울 이름: ");
      int shown = 0;
      for (Map.Entry<String, Integer> e : NamePlan.sites(plan).entrySet()) {
        if (shown++ == 6) {
          s.append(" …");
          break;
        }
        if (shown > 1) s.append(", ");
        s.append(e.getKey()).append(" (").append(e.getValue()).append(")");
      }
      s.append("\n제목이 잘리면 안 되는 파일은 체크를 풀어 주세요.");
    }
    summary.setText(s);
  }

  private void showPlan() {
    List<String> rows = new ArrayList<>();
    for (NamePlan.Item it : plan) rows.add(it.oldName + "\n→ " + it.newName);
    list.setAdapter(
        new ArrayAdapter<>(this, android.R.layout.simple_list_item_multiple_choice, rows));
    for (int i = 0; i < rows.size(); i++) list.setItemChecked(i, true);
    renameButton.setEnabled(!plan.isEmpty());
  }

  private List<NamePlan.Item> checkedItems() {
    List<NamePlan.Item> out = new ArrayList<>();
    SparseBooleanArray checked = list.getCheckedItemPositions();
    for (int i = 0; i < plan.size(); i++) if (checked.get(i)) out.add(plan.get(i));
    return out;
  }

  private void confirmRename() {
    List<NamePlan.Item> items = checkedItems();
    if (items.isEmpty()) {
      Toast.makeText(this, "체크한 파일이 없습니다", Toast.LENGTH_SHORT).show();
      return;
    }
    new AlertDialog.Builder(this)
        .setTitle("이름 바꾸기")
        .setMessage(items.size() + "개 파일의 이름을 바꿀까요?")
        .setPositiveButton("바꾸기", (d, w) -> rename(items))
        .setNegativeButton("취소", null)
        .show();
  }

  private void rename(List<NamePlan.Item> items) {
    renameButton.setEnabled(false);
    summary.setText("이름 바꾸는 중… 0/" + items.size());
    File d = dir;
    io.execute(
        () -> {
          int ok = 0;
          List<String> failed = new ArrayList<>();
          for (int i = 0; i < items.size(); i++) {
            NamePlan.Item it = items.get(i);
            if (renameOne(new File(d, it.oldName), new File(d, it.newName))) ok++;
            else failed.add(it.oldName);
            int done = i + 1;
            main.post(() -> summary.setText("이름 바꾸는 중… " + done + "/" + items.size()));
          }
          int okCount = ok;
          main.post(
              () -> {
                String msg = okCount + "개 이름을 바꿨습니다.";
                if (!failed.isEmpty()) {
                  msg += "\n실패 " + failed.size() + "개:\n" + String.join("\n", failed);
                }
                new AlertDialog.Builder(this)
                    .setTitle("완료")
                    .setMessage(msg)
                    .setPositiveButton("확인", null)
                    .show();
                load();
              });
        });
  }

  /**
   * Renames through MediaStore first so the media row (and Adownloader's link to it) keeps its id;
   * falls back to a plain file rename followed by a media scan.
   */
  private boolean renameOne(File from, File to) {
    if (!from.isFile() || to.exists()) return false;
    try {
      Uri table = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
      long id = -1;
      try (android.database.Cursor c =
          getContentResolver()
              .query(
                  table,
                  new String[] {MediaStore.MediaColumns._ID},
                  MediaStore.MediaColumns.DATA + "=?",
                  new String[] {from.getAbsolutePath()},
                  null)) {
        if (c != null && c.moveToFirst()) id = c.getLong(0);
      }
      if (id >= 0) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, to.getName());
        getContentResolver().update(ContentUris.withAppendedId(table, id), v, null, null);
        if (to.isFile() && !from.exists()) return true;
      }
    } catch (Exception ignored) {
      // Fall through to the file rename.
    }
    if (!from.exists() && to.isFile()) return true;
    if (!from.renameTo(to)) return false;
    MediaScannerConnection.scanFile(
        this, new String[] {from.getAbsolutePath(), to.getAbsolutePath()}, null, null);
    return true;
  }

  @Override
  protected void onDestroy() {
    io.shutdownNow();
    super.onDestroy();
  }
}
