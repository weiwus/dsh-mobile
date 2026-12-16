package io.github.weiwus.dshmobile;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;

import java.io.File;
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

        toolbar.setSubtitle(computerName());
        toolbar.inflateMenu(R.menu.menu_sessions);
        toolbar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_new) {
                showNewSessionDialog();
                return true;
            }
            if (id == R.id.action_switch) {
                showComputerChooser();
                return true;
            }
            if (id == R.id.action_about) {
                showAbout();
                return true;
            }
            if (id == R.id.action_check_update) {
                checkForUpdates(false);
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
        if (!autoChecked) {
            autoChecked = true;
            checkForUpdates(true);
        }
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
                toolbar.setSubtitle(computerName() + " · 已同步 " + clock.format(new Date()));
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

    /** 新建会话：先选工作区，再让电脑端创建，然后直接进入该会话。 */
    private void showNewSessionDialog() {
        new Thread(() -> {
            List<Model.Workspace> workspaces = null;
            String error = null;
            try {
                workspaces = api.workspaces();
            } catch (Exception e) {
                error = e instanceof Api.Failure
                        ? e.getMessage()
                        : "读取工作区失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            final List<Model.Workspace> list = workspaces;
            final String message = error;

            main.post(() -> {
                if (list == null) {
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                    return;
                }
                if (list.isEmpty()) {
                    Toast.makeText(this, "电脑上还没有工作区", Toast.LENGTH_LONG).show();
                    return;
                }
                CharSequence[] labels = new CharSequence[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    Model.Workspace workspace = list.get(i);
                    String name = workspace.title.isEmpty()
                            ? workspace.id.substring(0, Math.min(8, workspace.id.length()))
                            : workspace.title;
                    labels[i] = name + "（" + workspace.count + "）";
                }
                new AlertDialog.Builder(this)
                        .setTitle("在哪个工作区新建会话？")
                        .setItems(labels, (dialog, which) -> createSession(list.get(which)))
                        .setNegativeButton("取消", null)
                        .show();
            });
        }, "dsh-workspaces").start();
    }

    private void createSession(Model.Workspace workspace) {
        new Thread(() -> {
            try {
                String sessionId = api.createSession(workspace.id);
                main.post(() -> {
                    Intent intent = new Intent(this, SessionActivity.class);
                    intent.putExtra(SessionActivity.EXTRA_ID, sessionId);
                    intent.putExtra(SessionActivity.EXTRA_TITLE, "新会话");
                    startActivity(intent);
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "新建失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
            }
        }, "dsh-create").start();
    }

    /** 关于：手机端版本、包名、电脑端桥接版本、当前地址。 */
    private void showAbout() {
        final String local = "手机端 " + BuildConfig.VERSION_NAME
                + "（build " + BuildConfig.VERSION_CODE + "）\n"
                + "包名 " + BuildConfig.APPLICATION_ID + "\n"
                + "当前地址 " + api.activeAddress();
        new Thread(() -> {
            String bridge = "";
            try {
                bridge = api.ping().version;
            } catch (Exception ignored) {
                // 连不上就只显示手机端信息
            }
            final String line = bridge.isEmpty() ? "电脑端桥接 未连上" : ("电脑端桥接 " + bridge);
            main.post(() -> new AlertDialog.Builder(this)
                    .setTitle("关于")
                    .setMessage(local + "\n" + line)
                    .setPositiveButton("好", null)
                    .show());
        }, "dsh-about").start();
    }

    /** 切换电脑：列出所有已配对的电脑，并可添加、编辑、删除。 */
    private void showComputerChooser() {
        final List<Computer> computers = prefs.computers();
        if (computers.isEmpty()) {
            openPairing(false);
            return;
        }
        final int active = Math.min(prefs.activeIndex(), computers.size() - 1);
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < computers.size(); i++) {
            Computer computer = computers.get(i);
            String mark = i == active ? "✓ " : "    ";
            String address = computer.endpoints.isEmpty() ? "" : Computer.pretty(computer.endpoints.get(0));
            labels.add(mark + computer.displayName() + "  ·  " + address);
        }
        final int addIndex = labels.size();
        labels.add("＋ 添加电脑…");
        final int editIndex = labels.size();
        labels.add("编辑当前电脑…");
        final int deleteIndex = labels.size();
        labels.add("删除当前电脑…");

        new AlertDialog.Builder(this)
                .setTitle(R.string.action_switch_computer)
                .setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> {
                    if (which < computers.size()) {
                        if (which != active) {
                            prefs.setActive(which);
                            recreate();
                        }
                    } else if (which == addIndex) {
                        openPairing(false);
                    } else if (which == editIndex) {
                        openPairing(true);
                    } else if (which == deleteIndex) {
                        confirmRemove(active, computers.get(active));
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmRemove(int index, Computer computer) {
        new AlertDialog.Builder(this)
                .setTitle("删除「" + computer.displayName() + "」？")
                .setMessage("只删除手机上的配对信息，电脑本身不受影响。")
                .setPositiveButton("删除", (dialog, which) -> {
                    prefs.removeAt(index);
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 打开配对页：editActive 为真时编辑当前电脑，否则添加一台新的。 */
    private void openPairing(boolean editActive) {
        Intent intent = new Intent(this, PairActivity.class);
        intent.putExtra("repair", editActive);
        intent.putExtra("add", !editActive);
        startActivity(intent);
        finish();
    }

    /** 启动后自动查一次更新（每个进程一次）。 */
    private static boolean autoChecked = false;

    private void checkForUpdates(final boolean silent) {
        new Thread(() -> {
            UpdateChecker.Release release = null;
            String error = null;
            try {
                release = UpdateChecker.latest();
            } catch (Exception e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            final UpdateChecker.Release result = release;
            final String message = error;

            main.post(() -> {
                if (result == null) {
                    if (!silent) {
                        Toast.makeText(this, "检查更新失败：" + message, Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                if (!UpdateChecker.isNewer(result.version, BuildConfig.VERSION_NAME)) {
                    if (!silent) {
                        Toast.makeText(this, "已是最新版本 " + BuildConfig.VERSION_NAME, Toast.LENGTH_SHORT).show();
                    }
                    return;
                }
                promptUpdate(result);
            });
        }, "dsh-update-check").start();
    }

    private void promptUpdate(final UpdateChecker.Release release) {
        String notes = release.notes == null ? "" : release.notes.trim();
        if (notes.length() > 600) {
            notes = notes.substring(0, 600) + "…";
        }
        String size = release.apkSize > 0
                ? "（" + String.format(java.util.Locale.US, "%.1f", release.apkSize / 1024d / 1024d) + " MB）"
                : "";
        new AlertDialog.Builder(this)
                .setTitle("发现新版本 " + release.version)
                .setMessage("当前版本 " + BuildConfig.VERSION_NAME + size
                        + (notes.isEmpty() ? "" : "\n\n" + notes))
                .setPositiveButton("立即更新", (dialog, which) -> downloadUpdate(release))
                .setNegativeButton("稍后", null)
                .show();
    }

    private void downloadUpdate(final UpdateChecker.Release release) {
        Toast.makeText(this, "正在下载 " + release.version + " …", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                final File apk = Updater.download(this, release);
                main.post(() -> {
                    try {
                        Updater.install(this, apk);
                    } catch (Exception e) {
                        Toast.makeText(this,
                                "无法调起安装：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                                Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                final String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                main.post(() -> Toast.makeText(this, "更新失败：" + message, Toast.LENGTH_LONG).show());
            }
        }, "dsh-update-download").start();
    }

    private void repair() {
        // 不在这里清空配置：只有配对成功才会覆盖，中途返回仍保留原来的连接
        openPairing(true);
    }

    private String computerName() {
        Computer computer = prefs.active();
        return computer == null ? "" : computer.displayName();
    }
}
