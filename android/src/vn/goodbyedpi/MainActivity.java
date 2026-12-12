package vn.goodbyedpi;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

import vn.goodbyedpi.core.DpiProxy;

public final class MainActivity extends Activity {
    private static final int REQUEST_VPN = 1;
    private static final String HELP = "Cách hoạt động\n"
            + "• Tạo một VPN cục bộ ngay trên máy, không có máy chủ trung gian: dữ liệu vẫn đi thẳng "
            + "từ điện thoại tới Steam.\n"
            + "• Chuyển DNS sang Google (8.8.8.8) để tránh DNS nhà mạng trả về địa chỉ sai.\n"
            + "• Đặt proxy cục bộ cho các ứng dụng dùng proxy hệ thống (Chrome, đa số trình duyệt và "
            + "nhiều ứng dụng khác) rồi tách gói tin đầu tiên của mỗi kết nối để DPI không đọc được tên miền.\n\n"
            + "Sau khi bật, hãy đóng hẳn rồi mở lại Steam hoặc trình duyệt. Ứng dụng bỏ qua proxy hệ thống "
            + "chỉ được đổi DNS. Nếu chế độ Tương thích chưa vào được, hãy thử chế độ Mạnh.";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            render();
            handler.postDelayed(this, 1000);
        }
    };
    private TextView status;
    private TextView detail;
    private TextView stats;
    private Button toggle;
    private String notice;

    interface Choice {
        void chosen(int index);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setContentView(layout());
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_VPN) return;
        if (resultCode == RESULT_OK) startService(serviceIntent(DpiVpnService.ACTION_START));
        else notice = "Cần cho phép tạo kết nối VPN thì ứng dụng mới hoạt động được.";
        render();
    }

    private void onToggle() {
        notice = null;
        if (DpiVpnService.proxy() != null) {
            startService(serviceIntent(DpiVpnService.ACTION_STOP));
        } else {
            Intent consent = VpnService.prepare(this);
            if (consent != null) startActivityForResult(consent, REQUEST_VPN);
            else startService(serviceIntent(DpiVpnService.ACTION_START));
        }
        handler.postDelayed(this::render, 300);
    }

    private void reload() {
        if (DpiVpnService.proxy() != null) startService(serviceIntent(DpiVpnService.ACTION_RELOAD));
    }

    private Intent serviceIntent(String action) {
        return new Intent(this, DpiVpnService.class).setAction(action);
    }

    private void render() {
        DpiProxy proxy = DpiVpnService.proxy();
        boolean on = proxy != null;
        status.setText(on ? "● Đang bật" : "● Đang tắt");
        status.setTextColor(on ? 0xFF2E9E44 : 0xFF8A8A8A);
        String error = DpiVpnService.lastError();
        if (on) detail.setText("DNS Google 8.8.8.8 • proxy tách gói 127.0.0.1:" + proxy.port());
        else if (notice != null) detail.setText(notice);
        else if (error != null) detail.setText("Không bật được: " + error);
        else detail.setText("Nhấn Bật để dùng DNS Google và tách gói vượt DPI.");
        toggle.setText(on ? "Tắt" : "Bật");
        stats.setText(on ? String.format(Locale.ROOT, "Kết nối qua proxy: %d • đã tách gói: %d",
                proxy.connections(), proxy.splitConnections()) : "");
    }

    private View layout() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        column.setPadding(pad, pad, pad, pad);

        column.addView(text("GoodbyeDPI VN", 26, true));
        column.addView(text("Vượt chặn DPI cho Steam trên Android", 15, false));

        status = text("", 20, true);
        column.addView(status, topMargin(28));
        detail = text("", 14, false);
        column.addView(detail, topMargin(4));
        toggle = new Button(this);
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        toggle.setOnClickListener(v -> onToggle());
        column.addView(toggle, topMargin(16));
        stats = text("", 13, false);
        column.addView(stats, topMargin(8));

        section(column, "Cách tách gói", new String[] {
                "Tương thích: tách ở byte 2 (giống bản Windows/macOS)",
                "Mạnh: tách thêm giữa tên miền, nghỉ lâu hơn giữa các mảnh"
        }, Settings.mode(this), index -> Settings.setMode(this, index));
        section(column, "Áp dụng cho", new String[] {"Chỉ Steam", "Mọi trang web"},
                Settings.allHosts(this) ? 1 : 0, index -> Settings.setAllHosts(this, index == 1));

        column.addView(text(HELP, 14, false), topMargin(28));

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(column);
        return scroll;
    }

    private void section(LinearLayout column, String title, String[] options, int selected, Choice choice) {
        column.addView(text(title, 16, true), topMargin(28));
        RadioGroup group = new RadioGroup(this);
        int[] ids = new int[options.length];
        for (int i = 0; i < options.length; i++) {
            RadioButton button = new RadioButton(this);
            button.setId(View.generateViewId());
            button.setText(options[i]);
            button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            ids[i] = button.getId();
            group.addView(button);
        }
        group.check(ids[Math.max(0, Math.min(selected, ids.length - 1))]);
        group.setOnCheckedChangeListener((g, checkedId) -> {
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] == checkedId) {
                    choice.chosen(i);
                    reload();
                }
            }
        });
        column.addView(group);
    }

    private TextView text(String value, float sp, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT_BOLD);
            TypedValue primary = new TypedValue();
            if (getTheme().resolveAttribute(android.R.attr.textColorPrimary, primary, true)) {
                if (primary.resourceId != 0) view.setTextColor(getColorStateList(primary.resourceId));
                else view.setTextColor(primary.data);
            }
        }
        return view;
    }

    private LinearLayout.LayoutParams topMargin(int dp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(dp);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
