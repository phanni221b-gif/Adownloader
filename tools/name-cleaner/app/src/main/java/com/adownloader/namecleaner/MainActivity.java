package com.adownloader.namecleaner;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
  private static final int PICK_FOLDER = 1;
  private static final String PREF_TREE = "tree";

  private final ExecutorService io = Executors.newSingleThreadExecutor();
  private final Handler main = new Handler(Looper.getMainLooper());

  private Uri tree;
  private final List<String> names = new ArrayList<>();
  private final Map<String, String> docIds = new HashMap<>();
  private List<NamePlan.Item> plan = new ArrayList<>();

  private TextView folderText;
  private TextView summary;
  private RadioButton autoMode;
  private EditText prefixInput;
  private ListView list;
  private Button renameButton;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    buildUi();
    String saved = getPreferences(MODE_PRIVATE).getString(PREF_TREE, null);
    if (saved != null) {
      tree = Uri.parse(saved);
      load();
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

    Button pick = new Button(this);
    pick.setText("폴더 선택");
    pick.setOnClickListener(v -> pickFolder());
    root.addView(pick);

    folderText = new TextView(this);
    folderText.setText("영상이 있는 폴더를 고르세요 (예: Movies/Adownloader)");
    root.addView(folderText);

    RadioGroup modes = new RadioGroup(this);
    autoMode = new RadioButton(this);
    autoMode.setId(View.generateViewId());
    autoMode.setText("자동: 처음 나오는 \" - \" 앞부분 지우기");
    RadioButton custom = new RadioButton(this);
    custom.setId(View.generateViewId());
    custom.setText("직접 입력한 앞부분만 지우기");
    modes.addView(autoMode);
    modes.addView(custom);
    autoMode.setChecked(true);
    root.addView(modes);

    prefixInput = new EditText(this);
    prefixInput.setHint("예: 네이버카페 - ");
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

  private void pickFolder() {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    i.addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    // Start in Movies/Adownloader, where Adownloader saves videos.
    i.putExtra(
        DocumentsContract.EXTRA_INITIAL_URI,
        DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:Movies/Adownloader"));
    startActivityForResult(i, PICK_FOLDER);
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request != PICK_FOLDER || result != RESULT_OK || data == null || data.getData() == null)
      return;
    tree = data.getData();
    try {
      getContentResolver()
          .takePersistableUriPermission(
              tree,
              Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      SharedPreferences.Editor e = getPreferences(MODE_PRIVATE).edit();
      e.putString(PREF_TREE, tree.toString()).apply();
    } catch (SecurityException ignored) {
      // Still usable for this session.
    }
    load();
  }

  private void load() {
    Uri t = tree;
    folderText.setText("폴더: " + Uri.decode(t.getLastPathSegment()));
    summary.setText("파일 목록을 읽는 중…");
    io.execute(
        () -> {
          List<String> found = new ArrayList<>();
          Map<String, String> ids = new HashMap<>();
          String error = null;
          try {
            Uri children =
                DocumentsContract.buildChildDocumentsUriUsingTree(
                    t, DocumentsContract.getTreeDocumentId(t));
            try (Cursor c =
                getContentResolver()
                    .query(
                        children,
                        new String[] {
                          DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                          DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                          DocumentsContract.Document.COLUMN_MIME_TYPE
                        },
                        null,
                        null,
                        null)) {
              while (c != null && c.moveToNext()) {
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) continue;
                String name = c.getString(1);
                if (name == null) continue;
                found.add(name);
                ids.put(name, c.getString(0));
              }
            }
          } catch (Exception e) {
            error = e.getMessage();
          }
          found.sort(String.CASE_INSENSITIVE_ORDER);
          String err = error;
          main.post(
              () -> {
                names.clear();
                names.addAll(found);
                docIds.clear();
                docIds.putAll(ids);
                if (err != null) {
                  summary.setText("폴더를 읽지 못했습니다. 다시 선택해 주세요.\n" + err);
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
    if (tree == null) return;
    String custom = customPrefix();
    if (custom != null && custom.isEmpty()) {
      plan = new ArrayList<>();
      showPlan();
      summary.setText("지울 앞부분을 입력하세요. 파일 " + names.size() + "개");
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
    Uri t = tree;
    ContentResolver resolver = getContentResolver();
    io.execute(
        () -> {
          int ok = 0;
          List<String> failed = new ArrayList<>();
          for (int i = 0; i < items.size(); i++) {
            NamePlan.Item it = items.get(i);
            try {
              String id = docIds.get(it.oldName);
              Uri doc = DocumentsContract.buildDocumentUriUsingTree(t, id);
              if (DocumentsContract.renameDocument(resolver, doc, it.newName) != null) ok++;
              else failed.add(it.oldName);
            } catch (Exception e) {
              failed.add(it.oldName);
            }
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

  @Override
  protected void onDestroy() {
    io.shutdownNow();
    super.onDestroy();
  }
}
