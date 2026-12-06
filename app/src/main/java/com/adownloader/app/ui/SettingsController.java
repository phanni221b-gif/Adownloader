package com.adownloader.app.ui;

import android.app.*;
import android.content.*;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.PopupMenu;
import androidx.recyclerview.widget.*;
import com.adownloader.app.R;
import com.adownloader.app.jobs.DownloadJobs;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.snackbar.Snackbar;
import java.util.*;

public final class SettingsController {
  private final AppCompatActivity activity;
  private final SharedPreferences preferences;

  public SettingsController(AppCompatActivity activity) {
    this.activity = activity;
    preferences = activity.getSharedPreferences("appearance", 0);
    activity.findViewById(R.id.setting_popups).setOnClickListener(v -> showSites());
    activity
        .findViewById(R.id.setting_reset_popups)
        .setOnClickListener(
            v ->
                UiSheets.action(
                    activity,
                    R.drawable.ic_block,
                    "팝업 사이트 기록 초기화",
                    "항상 허용·항상 거부로 정한 사이트를 모두 지웁니다. 이후 새 창은 매번 묻습니다.",
                    "취소",
                    "초기화",
                    () -> {
                      new com.adownloader.app.browser.PopupPolicy(activity).clear();
                      Snackbar.make(
                              activity.findViewById(R.id.app_root),
                              "팝업 사이트 기록을 초기화했습니다.",
                              Snackbar.LENGTH_SHORT)
                          .show();
                    },
                    null,
                    null));
    activity.findViewById(R.id.setting_parallel_downloads).setOnClickListener(this::parallelMenu);
    activity.findViewById(R.id.setting_theme).setOnClickListener(this::themeMenu);
    activity
        .findViewById(R.id.setting_background)
        .setOnClickListener(
            v ->
                activity.startActivity(
                    new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())));
    String version = "";
    try {
      version =
          activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
    } catch (Exception ignored) {
    }
    ((TextView) activity.findViewById(R.id.app_version))
        .setText("버전 " + version + " · Gecko " + com.adownloader.app.BuildConfig.GECKO_VERSION);
    activity
        .findViewById(R.id.setting_diagnostics)
        .setOnClickListener(v -> DeviceDiagnostics.show(activity));
    activity
        .findViewById(R.id.setting_failure_share)
        .setOnClickListener(v -> FailureJournalUi.download(activity, 0));
    activity
        .findViewById(R.id.setting_failure_clear)
        .setOnClickListener(v -> FailureJournalUi.clear(activity));
    refresh();
  }

  public static int theme(Context context) {
    return context
        .getSharedPreferences("appearance", 0)
        .getInt("theme", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
  }

  public void refresh() {
    row(
        R.id.setting_popups,
        "팝업 허용·거부 사이트",
        "항상 허용하거나 항상 거부할 사이트를 추가하고 지웁니다");
    row(R.id.setting_reset_popups, "팝업 사이트 기록 초기화", "모든 사이트에서 새 창을 다시 매번 묻습니다");
    row(
        R.id.setting_parallel_downloads,
        "동시 다운로드",
        DownloadJobs.get(activity).parallelLimit() + "개까지 함께 받기");
    int mode = theme(activity);
    row(
        R.id.setting_theme,
        "테마",
        mode == AppCompatDelegate.MODE_NIGHT_YES
            ? "다크"
            : mode == AppCompatDelegate.MODE_NIGHT_NO ? "라이트" : "시스템 설정 따르기");
    boolean notifications =
        activity.getSystemService(NotificationManager.class).areNotificationsEnabled();
    row(
        R.id.setting_background,
        "알림",
        notifications
            ? "켜짐 · 앱을 닫아도 다운로드는 계속되고 진행 상황을 알려 줍니다"
            : "꺼짐 · 탭해서 켜면 진행 상황과 완료를 알려 줍니다");
    activity.findViewById(R.id.background_state).setVisibility(View.GONE);
    row(R.id.setting_diagnostics, "기기 진단 정보", "버전·화면 정보만 담습니다. 주소·쿠키는 포함하지 않습니다");
    row(R.id.setting_failure_share, "최근 실패 보고서 다운로드", "다운로드/ADownloader/Diagnostics 폴더에 JSON 파일로 저장합니다");
    row(R.id.setting_failure_clear, "진단 기록 모두 삭제", "기기에 저장된 실패 기록을 지웁니다");
  }

  /** Two-line setting: the title, and below it the current value or what the row does. */
  private void row(int id, String title, String summary) {
    MaterialButton button = activity.findViewById(id);
    android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder(title);
    int start = text.length();
    text.append('\n').append(summary);
    text.setSpan(
        new android.text.style.RelativeSizeSpan(0.86f),
        start,
        text.length(),
        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    text.setSpan(
        new android.text.style.ForegroundColorSpan(activity.getColor(R.color.ink_muted)),
        start,
        text.length(),
        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    button.setText(text);
    button.setContentDescription(title + ", " + summary);
  }

  private void parallelMenu(View anchor) {
    DownloadJobs jobs = DownloadJobs.get(activity);
    PopupMenu menu = new PopupMenu(activity, anchor);
    for (int count = 1; count <= DownloadJobs.MAX_PARALLEL; count++)
      menu.getMenu()
          .add(0, count, count, count + "개")
          .setCheckable(true)
          .setChecked(count == jobs.parallelLimit());
    menu.setOnMenuItemClickListener(
        item -> {
          jobs.setParallelLimit(item.getItemId());
          refresh();
          return true;
        });
    menu.show();
  }

  private void themeMenu(View anchor) {
    PopupMenu menu = new PopupMenu(activity, anchor);
    String[] labels = {"시스템 설정 따르기", "라이트", "다크"};
    int[] modes = {
      AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
      AppCompatDelegate.MODE_NIGHT_NO,
      AppCompatDelegate.MODE_NIGHT_YES
    };
    for (int i = 0; i < labels.length; i++)
      menu.getMenu()
          .add(0, i, i, labels[i])
          .setCheckable(true)
          .setChecked(theme(activity) == modes[i]);
    menu.setOnMenuItemClickListener(
        item -> {
          int mode = modes[item.getItemId()];
          preferences.edit().putInt("theme", mode).apply();
          activity.getDelegate().setLocalNightMode(mode);
          refresh();
          return true;
        });
    menu.show();
  }

  private void showSites() {
    com.adownloader.app.browser.PopupPolicy policy = new com.adownloader.app.browser.PopupPolicy(activity);
    List<Map.Entry<String, com.adownloader.app.browser.PopupPolicy.Rule>> rows = new ArrayList<>();
    View content = activity.getLayoutInflater().inflate(R.layout.sheet_list, null);
    ((TextView) content.findViewById(R.id.sheet_title)).setText("팝업 허용·거부 사이트");
    ((TextView) content.findViewById(R.id.sheet_subtitle))
        .setText("새 창을 요청한 사이트 기준으로 적용합니다. 목록에 없는 사이트는 매번 묻습니다.");
    MaterialButton add = new MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
    add.setId(R.id.popup_site_add);
    add.setText("사이트 추가");
    add.setIconResource(R.drawable.ic_browser);
    LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, UiSheets.dp(activity, 48));
    addParams.setMargins(UiSheets.dp(activity, 24), 0, UiSheets.dp(activity, 24), UiSheets.dp(activity, 8));
    ViewGroup root = (ViewGroup) content;
    root.addView(add, root.indexOfChild(content.findViewById(R.id.sheet_subtitle)) + 1, addParams);
    RecyclerView list = content.findViewById(R.id.sheet_list);
    list.setLayoutManager(new LinearLayoutManager(activity));
    BottomSheetDialog dialog = UiSheets.show(activity, content, true);
    content.findViewById(R.id.sheet_close).setOnClickListener(v -> dialog.dismiss());
    RecyclerView.Adapter<SiteHolder> adapter =
        new RecyclerView.Adapter<SiteHolder>() {
          @Override
          public SiteHolder onCreateViewHolder(ViewGroup parent, int type) {
            return new SiteHolder(activity.getLayoutInflater().inflate(R.layout.item_media, parent, false));
          }

          @Override
          public int getItemCount() {
            return rows.size();
          }

          @Override
          public void onBindViewHolder(SiteHolder holder, int position) {
            String key = rows.get(position).getKey();
            boolean allowed = rows.get(position).getValue() == com.adownloader.app.browser.PopupPolicy.Rule.ALLOW;
            ((TextView) holder.itemView.findViewById(R.id.media_title)).setText(key);
            ((TextView) holder.itemView.findViewById(R.id.media_type)).setText(allowed ? "항상 허용" : "항상 거부");
            holder.itemView.findViewById(R.id.media_host).setVisibility(View.GONE);
            holder.itemView.findViewById(R.id.media_metadata).setVisibility(View.GONE);
            holder.itemView.findViewById(R.id.media_collect).setVisibility(View.GONE);
            MaterialButton change = holder.itemView.findViewById(R.id.media_details);
            change.setVisibility(View.VISIBLE);
            change.setText(allowed ? "거부로 바꾸기" : "허용으로 바꾸기");
            change.setContentDescription(key + (allowed ? " 항상 거부로 바꾸기" : " 항상 허용으로 바꾸기"));
            change.setOnClickListener(
                v -> {
                  policy.set(key, allowed ? com.adownloader.app.browser.PopupPolicy.Rule.BLOCK : com.adownloader.app.browser.PopupPolicy.Rule.ALLOW);
                  reload(policy, rows, this, content);
                });
            MaterialButton remove = holder.itemView.findViewById(R.id.media_download);
            remove.setText("삭제");
            remove.setIconResource(R.drawable.ic_close);
            remove.setContentDescription(key + " 삭제");
            remove.setOnClickListener(
                v -> {
                  policy.remove(key);
                  reload(policy, rows, this, content);
                });
          }
        };
    list.setAdapter(adapter);
    add.setOnClickListener(v -> askSite(policy, () -> reload(policy, rows, adapter, content)));
    reload(policy, rows, adapter, content);
  }

  private void reload(
      com.adownloader.app.browser.PopupPolicy policy,
      List<Map.Entry<String, com.adownloader.app.browser.PopupPolicy.Rule>> rows,
      RecyclerView.Adapter<?> adapter,
      View content) {
    rows.clear();
    rows.addAll(policy.all().entrySet());
    adapter.notifyDataSetChanged();
    View view = content.findViewById(R.id.sheet_empty);
    view.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
    ((TextView) view.findViewById(R.id.empty_title)).setText("정한 사이트가 없습니다.");
    ((TextView) view.findViewById(R.id.empty_message)).setText("새 창을 열려는 사이트가 있으면 매번 묻습니다.");
  }

  /** "사이트 추가": a site name or address, and whether it is always allowed or always blocked. */
  private void askSite(com.adownloader.app.browser.PopupPolicy policy, Runnable added) {
    LinearLayout box = new LinearLayout(activity);
    box.setOrientation(LinearLayout.VERTICAL);
    int pad = UiSheets.dp(activity, 24);
    box.setPadding(pad, UiSheets.dp(activity, 8), pad, 0);
    EditText site = new EditText(activity);
    site.setId(R.id.popup_site_input);
    site.setHint("example.com 또는 https://example.com");
    site.setSingleLine(true);
    site.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    site.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    box.addView(site);
    RadioGroup choice = new RadioGroup(activity);
    choice.setOrientation(RadioGroup.HORIZONTAL);
    RadioButton allow = new RadioButton(activity), block = new RadioButton(activity);
    allow.setId(R.id.popup_site_allow);
    allow.setText("항상 허용");
    block.setId(R.id.popup_site_block);
    block.setText("항상 거부");
    choice.addView(allow);
    choice.addView(block);
    block.setChecked(true);
    box.addView(choice);
    androidx.appcompat.app.AlertDialog ask =
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle("사이트 추가")
            .setMessage("사이트 이름(example.com)은 http와 https 모두에 적용됩니다.")
            .setView(box)
            .setNegativeButton("취소", null)
            .setPositiveButton("추가", null)
            .create();
    ask.setOnShowListener(
        d ->
            ask.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(
                    v -> {
                      String key = com.adownloader.app.browser.PopupPolicy.siteKey(site.getText().toString());
                      if (key == null) {
                        site.setError("사이트 이름이나 http/https 주소를 입력해 주세요.");
                        return;
                      }
                      policy.set(
                          key,
                          allow.isChecked()
                              ? com.adownloader.app.browser.PopupPolicy.Rule.ALLOW
                              : com.adownloader.app.browser.PopupPolicy.Rule.BLOCK);
                      ask.dismiss();
                      added.run();
                    }));
    ask.show();
  }
  private static final class SiteHolder extends RecyclerView.ViewHolder {
    SiteHolder(View view) {
      super(view);
    }
  }
}
