package io.github.weiwus.dshmobile;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 会话列表：每隔几秒刷新一次，显示每个会话的状态与最近进展。 */
public class SessionsActivity extends AppCompatActivity {

    private static final long REFRESH_MS = 4000L;

    private Api api;
    private Prefs prefs;
    private SessionsAdapter adapter;
    private SwipeRefreshLayout refresh;
    private RecyclerView list;
    private TextView empty;
    private MaterialToolbar toolbar;
    private ChipGroup chipGroup;

    private final List<Model.Session> allSessions = new ArrayList<>();
    private final List<String> chipTitles = new ArrayList<>();
    private String selectedWorkspace = "";
    private BalanceBadge balanceBadge;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);

    private boolean loading;
    private boolean resumed;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!resumed) {
                return;
            }
            load(false);
            main.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = new Prefs(this);
        if (!prefs.paired()) {
            startActivity(new Intent(this, PairActivity.class));
            finish();
            return;
        }
        api = new Api(this);

        setContentView(R.layout.activity_sessions);
        toolbar = findViewById(R.id.toolbar);
        refresh = findViewById(R.id.refresh);
        list = findViewById(R.id.list);
        empty = findViewById(R.id.empty);
        chipGroup = findViewById(R.id.chipGroup);

        chipGroup.setOnCheckedStateChangeListener((group, checkedIds) -> {
            if (checkedIds.isEmpty()) {
                return;
            }
            View checked = group.findViewById(checkedIds.get(0));
            selectedWorkspace = checked == null ? "" : String.valueOf(checked.getTag());
            applyFilter();
        });

        toolbar.setSubtitle("正在连接…");
        toolbar.inflateMenu(R.menu.menu_sessions);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.action_repair) {
                repair();
                return true;
            }
            return false;
        });

        balanceBadge = BalanceBadge.install(this, toolbar, api);

        adapter = new SessionsAdapter(session -> {
            Intent intent = new Intent(this, SessionActivity.class);
            intent.putExtra(SessionActivity.EXTRA_ID, session.id);
            intent.putExtra(SessionActivity.EXTRA_TITLE, session.title);
            startActivity(intent);
        });
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);

        refresh.setOnRefreshListener(() -> load(true));
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        main.removeCallbacks(tick);
        load(true);
        main.postDelayed(tick, REFRESH_MS);
        balanceBadge.start();
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(tick);
        balanceBadge.stop();
        super.onPause();
    }

    private void load(final boolean userInitiated) {
        if (loading) {
            if (userInitiated) {
                refresh.setRefreshing(false);
            }
            return;
        }
        loading = true;
        if (userInitiated) {
            refresh.setRefreshing(true);
        }

        new Thread(() -> {
            List<Model.Session> result = null;
            String error = null;
            int status = 0;
            try {
                if (!api.isConnected() && !api.connect()) {
                    error = "连不上电脑\n\n" + api.probeReport()
                            + "\n\n检查：手机与电脑在同一 Wi-Fi，或都连在同一虚拟网（ZeroTier/Tailscale）；"
                            + "电脑上的桥接是否在运行。";
                } else {
                    result = api.sessions();
                }
            } catch (Api.Failure failure) {
                error = failure.getMessage();
                status = failure.status;
            } catch (Exception e) {
                error = "连不上电脑：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }

            final List<Model.Session> sessions = result;
            final String message = error;
            final int httpStatus = status;

            main.post(() -> {
                loading = false;
                refresh.setRefreshing(false);
                if (sessions == null) {
                    toolbar.setSubtitle(message);
                    if (adapter.getItemCount() == 0) {
                        empty.setText(message);
                        empty.setVisibility(View.VISIBLE);
                    }
                    if (httpStatus == 401 || httpStatus == 403) {
                        askRepair(message);
                    }
                    return;
                }
                allSessions.clear();
                allSessions.addAll(sessions);
                renderChips();
                applyFilter();
                toolbar.setSubtitle(api.activeAddress() + " · 已同步 " + clock.format(new Date()));
            });
        }, "dsh-sessions").start();
    }

    /** 工作区筛选条：与桌面一致，只列当前工作区，避免一屏几十个会话。 */
    private void renderChips() {
        List<String> titles = new ArrayList<>();
        for (Model.Session session : allSessions) {
            String title = session.workspaceTitle;
            if (!title.isEmpty() && !titles.contains(title)) {
                titles.add(title);
            }
        }
        if (titles.equals(chipTitles)) {
            return;
        }
        chipTitles.clear();
        chipTitles.addAll(titles);

        if (!selectedWorkspace.isEmpty() && !titles.contains(selectedWorkspace)) {
            selectedWorkspace = "";
        }

        chipGroup.removeAllViews();
        chipGroup.addView(makeChip("全部 " + allSessions.size(), ""));
        for (String title : titles) {
            chipGroup.addView(makeChip(title + " " + countOf(title), title));
        }

        for (int index = 0; index < chipGroup.getChildCount(); index++) {
            View child = chipGroup.getChildAt(index);
            if (selectedWorkspace.equals(String.valueOf(child.getTag()))) {
                chipGroup.check(child.getId());
                return;
            }
        }
        if (chipGroup.getChildCount() > 0) {
            chipGroup.check(chipGroup.getChildAt(0).getId());
        }
    }

    private Chip makeChip(String label, String tag) {
        Chip chip = new Chip(this);
        chip.setId(View.generateViewId());
        chip.setText(label);
        chip.setTag(tag);
        chip.setCheckable(true);
        chip.setClickable(true);
        chip.setTextSize(13f);
        return chip;
    }

    private int countOf(String workspaceTitle) {
        int count = 0;
        for (Model.Session session : allSessions) {
            if (workspaceTitle.equals(session.workspaceTitle)) {
                count++;
            }
        }
        return count;
    }

    private void applyFilter() {
        List<Model.Session> filtered = new ArrayList<>();
        for (Model.Session session : allSessions) {
            if (selectedWorkspace.isEmpty() || selectedWorkspace.equals(session.workspaceTitle)) {
                filtered.add(session);
            }
        }
        adapter.submit(filtered);
        empty.setText(filtered.isEmpty() ? getString(R.string.sessions_empty) : "");
        empty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void askRepair(String message) {
        new AlertDialog.Builder(this)
                .setTitle("连接失败")
                .setMessage(message)
                .setPositiveButton(R.string.action_repair, (dialog, which) -> repair())
                .setNegativeButton("稍后", null)
                .show();
    }

    private void repair() {
        // 不在这里清空配置：只有配对成功才会覆盖，中途返回仍保留原来的连接
        Intent intent = new Intent(this, PairActivity.class);
        intent.putExtra("repair", true);
        startActivity(intent);
        finish();
    }
}
