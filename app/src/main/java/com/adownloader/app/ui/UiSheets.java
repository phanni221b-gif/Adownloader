package com.adownloader.app.ui;

import android.app.Activity;
import android.view.*;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.adownloader.app.R;
import com.google.android.material.bottomsheet.*;
import com.google.android.material.button.MaterialButton;

/** Shared, inset-aware sheets. Width follows the window, capped on expanded Fold screens. */
public final class UiSheets {
  private UiSheets() {}

  private static final java.util.Map<
          Activity, java.util.List<java.lang.ref.WeakReference<BottomSheetDialog>>>
      openSheets = new java.util.WeakHashMap<>();

  public static void close(Activity activity) {
    var sheets = openSheets.remove(activity);
    if (sheets != null)
      for (var reference : sheets) {
        var dialog = reference.get();
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
      }
  }

  public static BottomSheetDialog show(Activity activity, View content, boolean tall) {
    BottomSheetDialog dialog = new BottomSheetDialog(activity);
    var sheets = openSheets.computeIfAbsent(activity, key -> new java.util.ArrayList<>());
    sheets.removeIf(reference -> reference.get() == null || !reference.get().isShowing());
    sheets.add(new java.lang.ref.WeakReference<>(dialog));
    int left = content.getPaddingLeft(),
        top = content.getPaddingTop(),
        right = content.getPaddingRight(),
        bottom = content.getPaddingBottom();
    content.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          android.graphics.Insets safe =
              insets.getInsets(
                  WindowInsets.Type.navigationBars()
                      | WindowInsets.Type.displayCutout()
                      | WindowInsets.Type.ime());
          v.setPadding(left + safe.left, top, right + safe.right, bottom + safe.bottom);
          return insets;
        });
    int[] cap = {0};
    dialog.setContentView(tall ? capped(activity, content, cap) : content);
    String[] previousBounds = {""};
    Runnable resize =
        () -> {
          android.graphics.Rect bounds =
              activity.getWindowManager().getCurrentWindowMetrics().getBounds();
          View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
          if (sheet == null) return;
          // Everything in the dialog window's own coordinates. The sheet is anchored to the bottom of
          // that window and pads the navigation bar and the keyboard itself, so its space is the
          // whole window (the keyboard does not shrink it: shrinking would slide the sheet down
          // behind the keyboard on the next relayout). Mixing in screen coordinates (the visible
          // display frame) pushed the sheet down by the window's offset on fold screens, past the
          // bottom of the screen.
          View root = sheet.getRootView();
          int w = root.getWidth() > 0 ? root.getWidth() : bounds.width();
          int h = root.getHeight() > 0 ? root.getHeight() : bounds.height();
          View activityRoot = activity.getWindow().getDecorView();
          int[] activityAt = new int[2], dialogAt = new int[2];
          activityRoot.getLocationOnScreen(activityAt);
          root.getLocationOnScreen(dialogAt);
          // The fold's panes are in the activity window's coordinates; moved into the dialog's.
          android.graphics.Rect pane =
              FoldLayoutController.sheetPane(
                  activity,
                  activityRoot.getWidth() > 0 ? activityRoot.getWidth() : w,
                  activityRoot.getHeight() > 0 ? activityRoot.getHeight() : h);
          pane.offset(activityAt[0] - dialogAt[0], activityAt[1] - dialogAt[1]);
          if (!pane.intersect(0, 0, w, h)) pane.set(0, 0, w, h);
          // A bottom sheet stays at the bottom: with a horizontal hinge it uses the lower part.
          FoldLayoutController.Geometry fold = FoldLayoutController.geometry(activity);
          if (fold != null && !fold.vertical && (fold.separating || fold.occluding) && pane.bottom < h) {
            int hingeBottom = fold.bounds.bottom + activityAt[1] - dialogAt[1];
            if (hingeBottom > 0 && hingeBottom < h) pane.set(pane.left, hingeBottom, pane.right, h);
          }
          int statusBar = 0;
          WindowInsets rootInsets = root.getRootWindowInsets();
          if (rootInsets != null)
            statusBar =
                rootInsets.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
          int room = pane.bottom - Math.max(pane.top, statusBar);
          String key =
              pane.toString() + ":" + room + ":" + activity.getResources().getDisplayMetrics().densityDpi;
          BottomSheetBehavior<?> behavior = dialog.getBehavior();
          if (!key.equals(previousBounds[0])) {
            previousBounds[0] = key;
            behavior.setMaxWidth(Math.min(pane.width(), dp(activity, 640)));
            behavior.setMaxHeight(Math.min((int) (pane.height() * 0.88f), room));
            cap[0] = behavior.getMaxHeight();
            if (tall) content.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            content.requestLayout();
          }
          int[] location = new int[2];
          sheet.getLocationInWindow(location);
          float naturalX = location[0] - sheet.getTranslationX(), naturalY = location[1] - sheet.getTranslationY();
          // Only moved sideways, and only when a hinge splits the window (half open like a book):
          // the sheet then sits in one pane. Vertically it always keeps the bottom sheet's own
          // position (bottom-anchored, at most the pane's height): moving it up or down as well
          // fought the sheet's own offset when its list scrolled and pushed it past the screen.
          boolean split = pane.left > 0 || pane.right < w;
          float dx = 0;
          if (split && fold != null) dx = pane.exactCenterX() - sheet.getWidth() / 2f - naturalX;
          sheet.setTranslationX(dx);
          sheet.setTranslationY(0);
        };
    AutoCloseable watch = FoldLayoutController.watch(activity, resize);
    content.addOnAttachStateChangeListener(
        new View.OnAttachStateChangeListener() {
          public void onViewAttachedToWindow(View v) {}

          public void onViewDetachedFromWindow(View v) {
            try {
              watch.close();
            } catch (Exception ignored) {
            }
          }
        });
    content.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> resize.run());
    dialog.setOnShowListener(
        d -> {
          resize.run();
          dialog.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
          dialog.getBehavior().setSkipCollapsed(true);
          content.requestApplyInsets();
        });
    dialog.show();
    return dialog;
  }

  /**
   * A tall sheet's content is held to the sheet's height once it would be taller: its scrolling part
   * (the list, weighted in the layout) shrinks and scrolls, and the buttons below it stay on screen
   * instead of being pushed past the bottom with the rest of a long list.
   */
  private static View capped(Activity activity, View content, int[] cap) {
    FrameLayout frame =
        new FrameLayout(activity) {
          @Override
          protected void onMeasure(int widthSpec, int heightSpec) {
            int mode = MeasureSpec.getMode(heightSpec), size = MeasureSpec.getSize(heightSpec);
            int limit = mode == MeasureSpec.UNSPECIFIED ? cap[0] : cap[0] > 0 ? Math.min(size, cap[0]) : size;
            if (limit > 0) heightSpec = MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST);
            super.onMeasure(widthSpec, heightSpec);
            if (limit > 0 && getMeasuredHeight() >= limit) {
              content.measure(
                  getChildMeasureSpec(widthSpec, 0, ViewGroup.LayoutParams.MATCH_PARENT),
                  MeasureSpec.makeMeasureSpec(limit, MeasureSpec.EXACTLY));
              setMeasuredDimension(getMeasuredWidth(), limit);
            }
          }
        };
    frame.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    return frame;
  }

  public static BottomSheetDialog action(
      Activity activity,
      int icon,
      String title,
      String message,
      String cancel,
      String confirm,
      Runnable accepted,
      String extra,
      Runnable extraAction) {
    return action(activity, icon, title, message, cancel, confirm, accepted, extra, extraAction, null, null);
  }

  /** As above, with a second extra choice under the first (for example "always block"). */
  public static BottomSheetDialog action(
      Activity activity,
      int icon,
      String title,
      String message,
      String cancel,
      String confirm,
      Runnable accepted,
      String extra,
      Runnable extraAction,
      String extra2,
      Runnable extra2Action) {
    View content = activity.getLayoutInflater().inflate(R.layout.sheet_action, null);
    ((android.widget.ImageView) content.findViewById(R.id.action_icon)).setImageResource(icon);
    ((TextView) content.findViewById(R.id.action_title)).setText(title);
    ((TextView) content.findViewById(R.id.action_message)).setText(message);
    BottomSheetDialog dialog = show(activity, content, false);
    MaterialButton no = content.findViewById(R.id.action_cancel),
        yes = content.findViewById(R.id.action_confirm),
        other = content.findViewById(R.id.action_extra);
    no.setText(cancel);
    no.setOnClickListener(v -> dialog.dismiss());
    if (confirm == null) yes.setVisibility(View.GONE);
    else {
      yes.setText(confirm);
      yes.setOnClickListener(
          v -> {
            dialog.dismiss();
            if (accepted != null) accepted.run();
          });
    }
    if (extra != null) {
      other.setVisibility(View.VISIBLE);
      other.setText(extra);
      other.setOnClickListener(
          v -> {
            dialog.dismiss();
            if (extraAction != null) extraAction.run();
          });
    }
    if (extra2 != null) {
      MaterialButton second = content.findViewById(R.id.action_extra2);
      second.setVisibility(View.VISIBLE);
      second.setText(extra2);
      second.setOnClickListener(
          v -> {
            dialog.dismiss();
            if (extra2Action != null) extra2Action.run();
          });
    }
    return dialog;
  }

  public static int dp(android.content.Context context, int value) {
    return Math.round(value * context.getResources().getDisplayMetrics().density);
  }
}
