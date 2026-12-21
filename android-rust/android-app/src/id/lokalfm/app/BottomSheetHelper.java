package id.lokalfm.app;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Custom dark acoustic-studio Bottom Sheet modals (replaces all stock AlertDialogs).
 * Matte #1A1A1A sheet, 14dp top radius, grab handle with drag-down dismiss, smooth slide-up entry.
 */
public final class BottomSheetHelper {
    private static final int BG_SHEET = Color.parseColor("#1A1A1A");
    private static final int BG_INPUT = Color.parseColor("#242424");
    private static final int BG_ROW_ACTIVE = Color.parseColor("#193424");
    private static final int BORDER = Color.parseColor("#2E2E2E");
    private static final int HANDLE_COLOR = Color.parseColor("#4A4A4A");
    private static final int FG_PRIMARY = Color.parseColor("#F5F5F5");
    private static final int FG_SECONDARY = Color.parseColor("#A8A8A8");
    private static final int FG_MUTED = Color.parseColor("#737373");
    private static final int ACCENT = Color.parseColor("#1DB954");
    private static final int DANGER = Color.parseColor("#EF4444");

    public interface InputCallback {
        void onSubmit(String value);
    }

    public static final class ActionItem {
        public final VectorIcons.Kind icon;
        public final String label;
        public final String subtitle;
        public final int tint;
        public final boolean selected;
        public final Runnable onClick;

        public ActionItem(VectorIcons.Kind icon, String label, Runnable onClick) {
            this(icon, label, "", FG_PRIMARY, false, onClick);
        }

        public ActionItem(VectorIcons.Kind icon, String label, boolean destructive, Runnable onClick) {
            this(icon, label, "", destructive ? DANGER : FG_PRIMARY, false, onClick);
        }

        public ActionItem(VectorIcons.Kind icon, String label, String subtitle, int tint, boolean selected, Runnable onClick) {
            this.icon = icon;
            this.label = label;
            this.subtitle = subtitle != null ? subtitle : "";
            this.tint = tint;
            this.selected = selected;
            this.onClick = onClick;
        }
    }

    private BottomSheetHelper() {}

    public static Dialog showActionSheet(
        Activity act,
        String title,
        String subtitle,
        String thumbUrl,
        List<ActionItem> items
    ) {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        final Dialog[] dlgRef = new Dialog[1];
        for (ActionItem item : items) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(act, 14), dp(act, 13), dp(act, 14), dp(act, 13));
            row.setMinimumHeight(dp(act, 52));
            if (item.selected) {
                row.setBackground(roundRect(BG_ROW_ACTIVE, dp(act, 8), 0, 0));
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            rlp.bottomMargin = dp(act, 4);
            row.setLayoutParams(rlp);

            if (item.icon != null) {
                ImageView iv = new ImageView(act);
                int iconColor = item.selected ? ACCENT : item.tint;
                iv.setImageDrawable(VectorIcons.make(item.icon, iconColor, dp(act, 20)));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(act, 22), dp(act, 22));
                ilp.rightMargin = dp(act, 14);
                row.addView(iv, ilp);
            }

            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView tv = new TextView(act);
            tv.setText(item.label);
            tv.setTextColor(item.selected ? ACCENT : item.tint);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            tv.setTypeface(Typeface.DEFAULT, item.selected ? Typeface.BOLD : Typeface.NORMAL);
            tv.setMaxLines(1);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(tv);

            if (!item.subtitle.isEmpty()) {
                TextView sub = new TextView(act);
                sub.setText(item.subtitle);
                sub.setTextColor(FG_SECONDARY);
                sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                sub.setMaxLines(1);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(sub);
            }
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (item.selected) {
                ImageView chk = new ImageView(act);
                chk.setImageDrawable(VectorIcons.make(VectorIcons.Kind.CHECK, ACCENT, dp(act, 18)));
                row.addView(chk, new LinearLayout.LayoutParams(dp(act, 20), dp(act, 20)));
            }

            row.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (item.onClick != null) item.onClick.run();
            });
            body.addView(row);
        }

        dlgRef[0] = showSheetInternal(act, title, subtitle, thumbUrl, body, false);
        return dlgRef[0];
    }

    public static Dialog showInputSheet(
        Activity act,
        String title,
        String subtitle,
        String hint,
        String initialValue,
        String positiveText,
        InputCallback cb
    ) {
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(act, 4), dp(act, 4), dp(act, 4), dp(act, 4));

        EditText input = styleInput(act, hint, initialValue);
        body.addView(input, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 46)
        ));

        TextView errTv = new TextView(act);
        errTv.setTextColor(DANGER);
        errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        errTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        elp.topMargin = dp(act, 6);
        body.addView(errTv, elp);

        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setGravity(Gravity.END);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        blp.topMargin = dp(act, 16);

        final Dialog[] dlgRef = new Dialog[1];

        Button cancelBtn = styleSecondaryButton(act, "Batal");
        cancelBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(act, 44), 1f);
        clp.rightMargin = dp(act, 8);
        btns.addView(cancelBtn, clp);

        Button okBtn = stylePrimaryButton(act, positiveText);
        okBtn.setOnClickListener(v -> {
            String val = input.getText().toString().trim();
            if (val.isEmpty()) {
                errTv.setText("Isian tidak boleh kosong");
                errTv.setVisibility(View.VISIBLE);
                return;
            }
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            if (cb != null) cb.onSubmit(val);
        });
        btns.addView(okBtn, new LinearLayout.LayoutParams(0, dp(act, 44), 1f));
        body.addView(btns, blp);

        dlgRef[0] = showSheetInternal(act, title, subtitle, null, body, true);
        return dlgRef[0];
    }

    public static Dialog showCustomSheet(Activity act, String title, String subtitle, View customBody) {
        return showSheetInternal(act, title, subtitle, null, customBody, true);
    }

    public static EditText styleInput(Activity act, String hint, String initial) {
        EditText et = new EditText(act);
        et.setHint(hint);
        if (initial != null && !initial.isEmpty()) {
            et.setText(initial);
            et.setSelection(initial.length());
        }
        et.setTextColor(FG_PRIMARY);
        et.setHintTextColor(FG_MUTED);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setSingleLine(true);
        et.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 10));
        et.setBackground(roundRect(BG_INPUT, dp(act, 8), dp(act, 1), BORDER));
        return et;
    }

    public static Button stylePrimaryButton(Activity act, String text) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.BLACK);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackground(roundRect(ACCENT, dp(act, 8), 0, 0));
        return b;
    }

    public static Button styleSecondaryButton(Activity act, String text) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(FG_PRIMARY);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackground(roundRect(BG_INPUT, dp(act, 8), dp(act, 1), BORDER));
        return b;
    }

    private static Dialog showSheetInternal(
        Activity act,
        String title,
        String subtitle,
        String thumbUrl,
        View body,
        boolean needsKeyboard
    ) {
        Dialog dlg = new Dialog(act);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setCanceledOnTouchOutside(true);

        LinearLayout sheet = new LinearLayout(act);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BG_SHEET);
        float r = dp(act, 14);
        bg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        bg.setStroke(dp(act, 1), BORDER);
        sheet.setBackground(bg);
        sheet.setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 22));

        // Grab handle header (drag down to dismiss)
        LinearLayout dragHeader = new LinearLayout(act);
        dragHeader.setOrientation(LinearLayout.VERTICAL);

        View handle = new View(act);
        handle.setBackground(roundRect(HANDLE_COLOR, dp(act, 2), 0, 0));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(act, 38), dp(act, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(act, 14);
        dragHeader.addView(handle, hlp);

        if ((title != null && !title.isEmpty()) || (thumbUrl != null && !thumbUrl.isEmpty())) {
            LinearLayout titleRow = new LinearLayout(act);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            trlp.bottomMargin = dp(act, 12);
            titleRow.setLayoutParams(trlp);

            if (thumbUrl != null && !thumbUrl.isEmpty()) {
                ImageView cover = new ImageView(act);
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackground(roundRect(BG_INPUT, dp(act, 6), 0, 0));
                cover.setClipToOutline(true);
                ArtworkLoader.load(cover, thumbUrl, dp(act, 44));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(act, 44), dp(act, 44));
                clp.rightMargin = dp(act, 12);
                titleRow.addView(cover, clp);
            }

            LinearLayout titleCol = new LinearLayout(act);
            titleCol.setOrientation(LinearLayout.VERTICAL);

            TextView titleTv = new TextView(act);
            titleTv.setText(title != null ? title : "");
            titleTv.setTextColor(FG_PRIMARY);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setMaxLines(2);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(titleTv);

            if (subtitle != null && !subtitle.isEmpty()) {
                TextView subTv = new TextView(act);
                subTv.setText(subtitle);
                subTv.setTextColor(FG_SECONDARY);
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                subTv.setMaxLines(1);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                );
                slp.topMargin = dp(act, 2);
                titleCol.addView(subTv, slp);
            }
            titleRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            dragHeader.addView(titleRow);

            View divider = new View(act);
            divider.setBackgroundColor(BORDER);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 1)
            );
            dlp.bottomMargin = dp(act, 10);
            dragHeader.addView(divider, dlp);
        }

        // Smooth drag-down gesture on sheet header to dismiss
        dragHeader.setOnTouchListener(new View.OnTouchListener() {
            float downY = 0f;
            float dy = 0f;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = e.getRawY();
                        dy = 0f;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        dy = Math.max(0f, e.getRawY() - downY);
                        sheet.setTranslationY(dy);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dy > dp(act, 85)) {
                            sheet.animate()
                                .translationY(dp(act, 360))
                                .setDuration(160)
                                .withEndAction(dlg::dismiss)
                                .start();
                        } else {
                            sheet.animate().translationY(0f).setDuration(160).start();
                        }
                        return true;
                }
                return false;
            }
        });
        sheet.addView(dragHeader);

        ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(body, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        sheet.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        dlg.setContentView(sheet);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setGravity(Gravity.BOTTOM);
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.dimAmount = 0.68f;
            lp.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
            win.setAttributes(lp);
            if (needsKeyboard) {
                win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
        }

        dlg.show();
        sheet.setTranslationY(dp(act, 280));
        sheet.animate()
            .translationY(0f)
            .setDuration(200)
            .setInterpolator(new DecelerateInterpolator())
            .start();
        return dlg;
    }

    private static GradientDrawable roundRect(int fill, int radiusPx, int strokeW, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeW > 0) d.setStroke(strokeW, strokeColor);
        return d;
    }

    private static int dp(Activity act, int v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }
}
