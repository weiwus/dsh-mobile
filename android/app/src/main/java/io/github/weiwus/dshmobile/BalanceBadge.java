package io.github.weiwus.dshmobile;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.Toolbar;

/**
 * 工具栏右上角的剩余额度徽标。
 *
 * 会话列表与会话详情共用：单价逻辑只有一处，两页显示始终一致。
 * 加在工具栏已有菜单之后，因此会排在溢出菜单左侧。
 */
public final class BalanceBadge {

    private static final long REFRESH_MS = 60_000L;

    private final Activity activity;
    private final Api api;
    private final TextView view;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            main.postDelayed(this, REFRESH_MS);
        }
    };

    private BalanceBadge(Activity activity, Api api, TextView view) {
        this.activity = activity;
        this.api = api;
        this.view = view;
    }

    /** 把一个额度徽标挂到工具栏右侧，并返回它的控制器。 */
    public static BalanceBadge install(Activity activity, Toolbar toolbar, Api api) {
        TextView view = new TextView(activity);
        view.setText("额度 —");
        view.setTextSize(13f);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextColor(activity.getColor(R.color.text_muted));
        view.setPadding(dp(activity, 6), dp(activity, 2), dp(activity, 6), dp(activity, 2));

        Toolbar.LayoutParams params = new Toolbar.LayoutParams(
                Toolbar.LayoutParams.WRAP_CONTENT, Toolbar.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        params.rightMargin = dp(activity, 2);
        toolbar.addView(view, params);

        BalanceBadge badge = new BalanceBadge(activity, api, view);
        view.setOnClickListener(v -> badge.refresh());
        return badge;
    }

    /** 页面可见时开始刷新（立即拉一次，之后每分钟一次）。 */
    public void start() {
        stop();
        refresh();
        main.postDelayed(tick, REFRESH_MS);
    }

    /** 页面不可见时停止刷新，避免后台空转。 */
    public void stop() {
        main.removeCallbacks(tick);
    }

    public void refresh() {
        new Thread(() -> {
            Model.Balance balance = null;
            try {
                balance = api.balance();
            } catch (Exception ignored) {
                // 额度是附加信息：拿不到就保留上一次显示
            }
            final Model.Balance result = balance;
            main.post(() -> render(result));
        }, "dsh-balance").start();
    }

    private void render(Model.Balance balance) {
        if (balance == null || !balance.ok) {
            view.setText("额度 —");
            view.setTextColor(activity.getColor(R.color.text_muted));
            view.setOnLongClickListener(null);
            return;
        }
        view.setText(balance.symbol() + balance.total);
        view.setTextColor(activity.getColor(R.color.accent));
        view.setOnLongClickListener(v -> {
            Toast.makeText(activity,
                    "充值 " + balance.symbol() + balance.recharge
                            + " · 赠送 " + balance.symbol() + balance.bonus,
                    Toast.LENGTH_SHORT).show();
            return true;
        });
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
