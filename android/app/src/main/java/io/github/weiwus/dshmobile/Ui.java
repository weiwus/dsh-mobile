package io.github.weiwus.dshmobile;

import android.content.Context;

/** 状态文案与配色的统一入口。 */
public final class Ui {

    private Ui() {
    }

    public static int statusLabel(String status) {
        switch (status) {
            case "running":
                return R.string.status_running;
            case "waiting":
                return R.string.status_waiting;
            case "error":
                return R.string.status_error;
            default:
                return R.string.status_idle;
        }
    }

    public static int statusColor(Context context, String status) {
        switch (status) {
            case "running":
                return context.getColor(R.color.success);
            case "waiting":
                return context.getColor(R.color.warning);
            case "error":
                return context.getColor(R.color.danger);
            default:
                return context.getColor(R.color.text_secondary);
        }
    }
}
