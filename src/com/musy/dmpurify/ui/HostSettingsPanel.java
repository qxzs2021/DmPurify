package com.musy.dmpurify.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.musy.dmpurify.Ver;
import com.musy.dmpurify.core.ConfigKeys;
import com.musy.dmpurify.core.ConfigStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 净化助手开关列表：原生 ScrollView + 原生 Switch（可滚动、可点击、状态实时）。
 * 颜色由宿主 Compose 主题色注入（页面背景、卡片容器色、文字主色、品牌色）。
 */
public final class HostSettingsPanel {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final String[] GROUP_TITLES = {"广告", "检测", "净化", "任务", "其他"};
    private static final String[][][] GROUPS = {
            {{"reward", "秒发奖"}, {"interstitial", "插屏秒发奖"}, {"smooth", "干掉广告遮罩"}},
            {{"guard", "关掉加固和检测"}},
            {{"splashEnabled", "跳过启动页广告"}, {"skipFirstLaunch", "第一次打开也跳过"},
                    {"hideContinueWatching", "隐藏「继续观看」"}, {"hideVipRedeem", "隐藏「免费兑换」"},
                    {"hideVipBanner", "隐藏「SVIP 尊享」"}, {"hideTaskTab", "去掉「任务」入口"},
                    {"hideWelfarePromo", "隐藏「升级会员」"}, {"hideMePromo", "隐藏会员推广"},
                    {"hideEpisodePromo", "隐藏两个会员横幅"}},
            {{"autoSignIn", "自动签到"}, {"autoWatch", "自动看视频"}},
            {{"blockTinker", "阻止热更新补丁"}, {"blockUpdate", "不检查更新"}, {"toast", "提示"}}
    };

    private HostSettingsPanel() { }

    /** 创建开关列表（原生可滚动）。palette: 0=页面背景 1=卡片容器 2=文字主色 3=品牌色 */
    public static View createBody(Context context, int[] palette) {
        return new SettingsBody(context, palette);
    }

    /** 主题变化后重刷颜色（宿主重组回调里调用）。 */
    public static void applyPalette(View view, int[] palette) {
        if (view instanceof SettingsBody) ((SettingsBody) view).applyPalette(palette);
    }

    private static final class SettingsBody extends LinearLayout {
        private final TextView status;
        private final Map<String, Switch> switches = new LinkedHashMap<>();
        private final List<TextView> headings = new ArrayList<>();
        private final List<TextView> labels = new ArrayList<>();
        private final List<LinearLayout> cards = new ArrayList<>();
        private final List<View> dividers = new ArrayList<>();
        private final int[] palette;
        private boolean configReady;
        private boolean loading;

        SettingsBody(Context context, int[] p) {
            super(context);
            setOrientation(VERTICAL);
            palette = p;
            // 页面背景由 Compose 父 Modifier 使用宿主真实主题绘制；原生层透明透出。 
            setBackgroundColor(android.graphics.Color.TRANSPARENT);

            ScrollView scroll = new ScrollView(context);
            scroll.setFillViewport(true);
            scroll.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            scroll.setVerticalScrollBarEnabled(false);
            LinearLayout content = new LinearLayout(context);
            content.setOrientation(VERTICAL);
            content.setPadding(dp(16), 0, dp(16), dp(8));
            for (int group = 0; group < GROUPS.length; group++) {
                String section = GROUP_TITLES[group];
                TextView heading = new TextView(context);
                heading.setText(section);
                heading.setTextSize(13);
                heading.setTextColor(p[2]);
                headings.add(heading);
                heading.setGravity(Gravity.CENTER_VERTICAL);
                LayoutParams hp = new LayoutParams(LayoutParams.MATCH_PARENT, dp(36));
                if (group > 0) hp.topMargin = dp(10);
                content.addView(heading, hp);

                LinearLayout card = new LinearLayout(context);
                card.setOrientation(VERTICAL);
                card.setBackgroundColor(p[1]);
                card.setPadding(dp(14), 0, dp(12), 0);
                cards.add(card);
                content.addView(card, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
                int groupLen = GROUPS[group].length;
                for (int row = 0; row < groupLen; row++) {
                    addToggleRow(card, GROUPS[group][row][0], GROUPS[group][row][1]);
                    // 组内连续项之间的分割线（宿主 SettingCell 用 HorizontalDivider，这里用原生 View 复刻）
                    if (row < groupLen - 1) {
                        View divider = new View(context);
                        divider.setBackgroundColor(p.length > 4 ? p[4] : p[1]);
                        dividers.add(divider);
                        card.addView(divider, new LayoutParams(LayoutParams.MATCH_PARENT, dp(1f)));
                    }
                }
            }
            scroll.addView(content);
            addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

            status = new TextView(context);
            status.setTextSize(12);
            status.setTextColor(p[2]);
            status.setGravity(Gravity.CENTER_VERTICAL);
            status.setPadding(0, dp(10), 0, dp(4));
            status.setClickable(true);
            status.setFocusable(true);
            status.setOnClickListener(v -> loadConfig());
            addView(status, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            applyPalette(p);
            loadConfig();
        }

        private void applyPalette(int[] p) {
            if (p == null || p.length < 5) return;
            System.arraycopy(p, 0, palette, 0, Math.min(p.length, palette.length));
            // Derive the surface from the actual page token: darker screens get a
            // visibly lifted charcoal card; light screens get a subtly inset surface.
            // This avoids a stale light bgColorContainer producing white cards on dark pages.
            boolean darkPage = palette.length > 6
                    ? palette[6] == 1 : isDark(palette[0]);
            int cardColor = darkPage
                    ? blend(palette[0], android.graphics.Color.BLACK, 0.16f)
                    : blend(palette[1], android.graphics.Color.BLACK, 0.035f);
            int dividerColor = withAlpha(palette[4], Math.round(
                    android.graphics.Color.alpha(palette[4]) * (darkPage ? 0.58f : 0.68f)));
            // Resolve foreground from the final surface itself, not from the global
            // theme flag or a possibly stale color-scheme text token.
            int primaryText = isDark(cardColor) ? 0xffeeeeee : 0xff202124;
            int headingText = blend(primaryText, cardColor, 0.34f);
            for (TextView heading : headings) heading.setTextColor(headingText);
            for (TextView label : labels) label.setTextColor(primaryText);
            for (LinearLayout card : cards) card.setBackground(cardDrawable(cardColor));
            for (View divider : dividers) divider.setBackgroundColor(dividerColor);
            for (java.util.Map.Entry<String, Switch> e : switches.entrySet()) {
                Switch toggle = e.getValue();
                int[][] states = {new int[]{android.R.attr.state_checked},
                        new int[]{-android.R.attr.state_checked}};
                toggle.setThumbTintList(new ColorStateList(states,
                        new int[]{palette[3], primaryText}));
                toggle.setTrackTintList(new ColorStateList(states,
                        new int[]{withAlpha(palette[3], 110), withAlpha(primaryText, 60)}));
            }
            status.setTextColor(primaryText);
        }

        private void addToggleRow(LinearLayout card, String key, String title) {
            LinearLayout row = new LinearLayout(getContext());
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView label = new TextView(getContext());
            label.setText(title);
            label.setTextSize(15);
            label.setTextColor(palette[2]);
            labels.add(label);
            label.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(label, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
            Switch toggle = new Switch(getContext());
            toggle.setContentDescription(title);
            int[][] states = {new int[]{android.R.attr.state_checked}, new int[]{-android.R.attr.state_checked}};
            toggle.setThumbTintList(new ColorStateList(states,
                    new int[]{palette[3], palette[2]}));
            toggle.setTrackTintList(new ColorStateList(states,
                    new int[]{withAlpha(palette[3], 110), withAlpha(palette[2], 60)}));
            row.addView(toggle, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
            card.addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, dp(48)));
            switches.put(key, toggle);
            toggle.setOnCheckedChangeListener((button, checked) -> saveToggle(key, toggle, checked));
        }

        private void loadConfig() {
            if (loading) return;
            loading = true;
            status.setText("正在读取配置…");
            new Thread(() -> {
                Map<String, String> values = ConfigStore.loadAll();
                MAIN.post(() -> {
                    loading = false;
                    if (values == null) {
                        configReady = false;
                        for (Switch toggle : switches.values()) toggle.setEnabled(false);
                        status.setText("配置暂不可读；点击重试");
                        return;
                    }
                    configReady = true;
                    for (String[][] group : GROUPS) {
                        for (String[] item : group) {
                            String key = item[0];
                            Switch toggle = switches.get(key);
                            String value = values.get(key);
                            if (value == null) value = ConfigKeys.defaultOf(key);
                            toggle.setOnCheckedChangeListener(null);
                            toggle.setChecked(isEnabled(value));
                            toggle.setEnabled(true);
                            toggle.setOnCheckedChangeListener((button, checked) -> saveToggle(key, toggle, checked));
                        }
                    }
                    status.setText("版本 " + Ver.NAME + " · 配置保存在宿主私有目录");
                });
            }, "dmpurify-settings-load").start();
        }

        private void saveToggle(String key, Switch toggle, boolean checked) {
            if (!configReady || !toggle.isEnabled()) return;
            toggle.setEnabled(false);
            status.setText("正在保存…");
            new Thread(() -> {
                boolean written = ConfigStore.updateBoolean(key, checked);
                Map<String, String> latest = written ? ConfigStore.loadAll() : null;
                MAIN.post(() -> {
                    if (written && latest != null) {
                        toggle.setOnCheckedChangeListener(null);
                        toggle.setChecked(isEnabled(latest.get(key)));
                        toggle.setEnabled(true);
                        toggle.setOnCheckedChangeListener((button, next) -> saveToggle(key, toggle, next));
                        status.setText("已保存并回读确认");
                    } else {
                        toggle.setOnCheckedChangeListener(null);
                        toggle.setChecked(!checked);
                        toggle.setEnabled(configReady);
                        toggle.setOnCheckedChangeListener((button, next) -> saveToggle(key, toggle, next));
                        status.setText("保存失败，状态已回滚");
                    }
                });
            }, "dmpurify-settings-save-" + key).start();
        }

        private android.graphics.drawable.Drawable cardDrawable(int color) {
            android.graphics.drawable.GradientDrawable drawable = new android.graphics.drawable.GradientDrawable();
            drawable.setColor(color);
            // Match host MyukoShapes.mediumSmall card corner, scaled for device density.
            drawable.setCornerRadius(dp(8f));
            return drawable;
        }

        private static boolean isDark(int color) {
            double luminance = 0.2126 * android.graphics.Color.red(color)
                    + 0.7152 * android.graphics.Color.green(color)
                    + 0.0722 * android.graphics.Color.blue(color);
            return luminance < 128.0;
        }

        private static int blend(int foreground, int background, float amount) {
            float t = Math.max(0f, Math.min(1f, amount));
            int a = Math.round(android.graphics.Color.alpha(foreground) * (1f - t)
                    + android.graphics.Color.alpha(background) * t);
            int r = Math.round(android.graphics.Color.red(foreground) * (1f - t)
                    + android.graphics.Color.red(background) * t);
            int g = Math.round(android.graphics.Color.green(foreground) * (1f - t)
                    + android.graphics.Color.green(background) * t);
            int b = Math.round(android.graphics.Color.blue(foreground) * (1f - t)
                    + android.graphics.Color.blue(background) * t);
            return android.graphics.Color.argb(a, r, g, b);
        }

        private int dp(float value) {
            return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
        }

        private static boolean isEnabled(String value) {
            return "true".equalsIgnoreCase(value) || "1".equals(value) || "yes".equalsIgnoreCase(value);
        }

        private static int withAlpha(int color, int alpha) {
            return (color & 0x00ffffff) | ((alpha & 0xff) << 24);
        }
    }
}
