package io.github.weiwus.dshmobile;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 单个会话：实时进度流 + 提交新指令。 */
public class SessionActivity extends AppCompatActivity {

    public static final String EXTRA_ID = "session_id";
    public static final String EXTRA_TITLE = "session_title";

    private static final long POLL_MS = 2500L;
    private static final long WAIT_TIMEOUT_MS = 10 * 60 * 1000L;

    private Api api;
    private MessagesAdapter adapter;
    private RecyclerView list;
    private LinearLayoutManager layoutManager;
    private MaterialToolbar toolbar;
    private EditText etInput;
    private MaterialButton btnSend;
    private TextView stateText;
    private LinearLayout questionBox;
    private MaterialButton btnImage;
    private TextView imageInfo;
    private BalanceBadge balanceBadge;

    /** 待发送的图片与待回答问题。 */
    private final List<Model.Image> pendingImages = new ArrayList<>();
    private final List<Model.Question> pendingQuestions = new ArrayList<>();
    private final Map<String, Map<String, List<String>>> selections = new HashMap<>();

    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) {
                    addImage(uri);
                }
            });

    private final Handler main = new Handler(Looper.getMainLooper());

    private String sessionId = "";
    private String cursor = "";
    private boolean destroyed;
    private List<Model.Msg> currentMessages = new ArrayList<>();
    private boolean polling = false;
    private boolean waitingForAnswer = false;
    private long waitingSince = 0L;
    private int baselineAssistant = 0;
    private boolean firstResume = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        sessionId = getIntent().getStringExtra(EXTRA_ID);
        if (TextUtils.isEmpty(sessionId)) {
            finish();
            return;
        }
        api = new Api(this);

        setContentView(R.layout.activity_session);
        toolbar = findViewById(R.id.toolbar);
        list = findViewById(R.id.list);
        stateText = findViewById(R.id.stateText);
        questionBox = findViewById(R.id.questionBox);
        etInput = findViewById(R.id.etInput);
        btnSend = findViewById(R.id.btnSend);
        btnImage = findViewById(R.id.btnImage);
        imageInfo = findViewById(R.id.imageInfo);

        btnImage.setOnClickListener(v -> pickImage.launch("image/*"));
        imageInfo.setOnClickListener(v -> {
            pendingImages.clear();
            renderPendingImages();
        });

        String title = getIntent().getStringExtra(EXTRA_TITLE);
        toolbar.setTitle(TextUtils.isEmpty(title) ? "会话" : title);
        toolbar.setNavigationOnClickListener(v -> finish());

        adapter = new MessagesAdapter(this);
        layoutManager = new LinearLayoutManager(this);
        layoutManager.setStackFromEnd(true);
        list.setLayoutManager(layoutManager);
        list.setAdapter(adapter);

        btnSend.setOnClickListener(v -> send());

        balanceBadge = BalanceBadge.install(this, toolbar, api);

        loadInitial();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (balanceBadge != null) {
            balanceBadge.start();
        }
        if (firstResume) {
            firstResume = false;
        } else if (!destroyed) {
            // 回到前台只拉一次；只有“正在等电脑”时才会继续轮询
            refreshOnce();
        }
    }

    @Override
    protected void onPause() {
        if (balanceBadge != null) {
            balanceBadge.stop();
        }
        stopPolling();
        super.onPause();
    }

    private void loadInitial() {
        new Thread(() -> {
            try {
                if (!api.isConnected() && !api.connect()) {
                    throw new IOException("连不上电脑：所有地址都试过了");
                }
                Model.Snapshot snapshot = api.snapshot(sessionId);
                main.post(() -> {
                    if (!destroyed) {
                        onSnapshot(snapshot);
                    }
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "连不上电脑：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> stateText.setText(message));
            }
        }, "dsh-snapshot").start();
    }

    // ---------------- 回合制轮询 ----------------
    // 手机只在“等电脑回答”时轮询；拿到回答就停，不保持长连接。

    private static boolean isBusyStatus(String status) {
        return "running".equals(status) || "waiting".equals(status);
    }

    private static int countAssistant(List<Model.Msg> messages) {
        int count = 0;
        for (Model.Msg message : messages) {
            if ("assistant".equals(message.role)) {
                count++;
            }
        }
        return count;
    }

    /** 每次拿到快照（首次加载 / 轮询 / 回到前台刷新）都走这里。 */
    private void onSnapshot(Model.Snapshot snapshot) {
        boolean stick = isNearBottom();
        adapter.setAll(snapshot.messages);
        currentMessages = snapshot.messages;
        applyQuestions(snapshot.questions);
        cursor = snapshot.cursor;
        stateText.setVisibility(View.GONE);
        applyStatus(snapshot.session);
        if (stick) {
            scrollToBottom();
        }

        boolean busy = isBusyStatus(snapshot.session.status);
        if (waitingForAnswer) {
            if (countAssistant(snapshot.messages) > baselineAssistant && !busy) {
                waitingForAnswer = false;
            } else if (!busy && System.currentTimeMillis() - waitingSince > WAIT_TIMEOUT_MS) {
                waitingForAnswer = false;
            }
        }

        boolean shouldPoll = waitingForAnswer || busy
                || (snapshot.questions != null && !snapshot.questions.isEmpty());
        if (shouldPoll) {
            startPolling();
        } else {
            stopPolling();
        }
    }

    private void startPolling() {
        if (destroyed) {
            return;
        }
        polling = true;
        main.removeCallbacks(pollTask);
        main.postDelayed(pollTask, POLL_MS);
    }

    private void stopPolling() {
        polling = false;
        main.removeCallbacks(pollTask);
    }

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !polling) {
                return;
            }
            new Thread(() -> {
                try {
                    Model.Snapshot snapshot = api.snapshot(sessionId);
                    main.post(() -> {
                        if (!destroyed) {
                            onSnapshot(snapshot);
                        }
                    });
                } catch (Exception e) {
                    main.post(() -> {
                        if (destroyed || !polling) {
                            return;
                        }
                        // 一次失败不急着停：等回答期间网络抖动很常见
                        main.removeCallbacks(pollTask);
                        main.postDelayed(pollTask, POLL_MS + 3000L);
                    });
                }
            }, "dsh-poll").start();
        }
    };

    private void refreshOnce() {
        new Thread(() -> {
            try {
                Model.Snapshot snapshot = api.snapshot(sessionId);
                main.post(() -> {
                    if (!destroyed) {
                        onSnapshot(snapshot);
                    }
                });
            } catch (Exception ignored) {
                // 读不到就保持现状；等待期间下一轮 poll 会再试
            }
        }, "dsh-refresh").start();
    }

    private void applyStatus(Model.Session session) {
        toolbar.setSubtitle(getString(Ui.statusLabel(session.status)));
    }

    private void send() {
        final String text = etInput.getText().toString().trim();
        if (text.isEmpty() && pendingImages.isEmpty()) {
            return;
        }
        final List<Model.Image> images = new ArrayList<>(pendingImages);
        btnSend.setEnabled(false);
        new Thread(() -> {
            try {
                api.prompt(sessionId, text, images);
                main.post(() -> {
                    etInput.setText("");
                    pendingImages.clear();
                    renderPendingImages();
                    btnSend.setEnabled(true);
                    // 进入了“等电脑回答”的回合：开始轮询，拿到回答会自动停
                    baselineAssistant = countAssistant(currentMessages);
                    waitingSince = System.currentTimeMillis();
                    waitingForAnswer = true;
                    startPolling();
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "发送失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> {
                    btnSend.setEnabled(true);
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                });
            }
        }, "dsh-prompt").start();
    }

    // ---------------- 图片 ----------------

    private void addImage(final Uri uri) {
        new Thread(() -> {
            try {
                Bitmap bitmap = decodeScaled(uri, 1600);
                if (bitmap == null) {
                    throw new IOException("无法读取这张图片");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out);
                String base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);

                Model.Image image = new Model.Image();
                image.name = "photo.jpg";
                image.mediaType = "image/jpeg";
                image.data = base64;

                main.post(() -> {
                    if (pendingImages.size() >= 4) {
                        Toast.makeText(this, "最多一次发送 4 张图片", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    pendingImages.add(image);
                    renderPendingImages();
                });
            } catch (Exception e) {
                main.post(() -> Toast.makeText(this, "图片处理失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "dsh-image").start();
    }

    /** 按目标长边降采样解码，避免把几十兆的原图读进内存。 */
    private Bitmap decodeScaled(Uri uri, int maxSide) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= maxSide || bounds.outHeight / (sample * 2) >= maxSide) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            return BitmapFactory.decodeStream(in, null, options);
        }
    }

    private void renderPendingImages() {
        if (pendingImages.isEmpty()) {
            imageInfo.setVisibility(View.GONE);
            return;
        }
        imageInfo.setVisibility(View.VISIBLE);
        imageInfo.setText("已选 " + pendingImages.size() + " 张图片（点此清除）");
    }

    private boolean isNearBottom() {
        if (adapter.getItemCount() == 0) {
            return true;
        }
        return layoutManager.findLastVisibleItemPosition() >= adapter.getItemCount() - 2;
    }

    private void scrollToBottom() {
        list.post(() -> {
            int count = adapter.getItemCount();
            if (count > 0) {
                list.scrollToPosition(count - 1);
            }
        });
    }

    // ---------------- 提问 ----------------

    private void applyQuestions(List<Model.Question> questions) {
        pendingQuestions.clear();
        if (questions != null) {
            pendingQuestions.addAll(questions);
        }
        renderQuestions();
    }

    private void upsertQuestion(Model.Question question) {
        for (int i = 0; i < pendingQuestions.size(); i++) {
            if (pendingQuestions.get(i).callId.equals(question.callId)) {
                pendingQuestions.set(i, question);
                renderQuestions();
                return;
            }
        }
        pendingQuestions.add(question);
        renderQuestions();
    }

    private void removeQuestion(String callId) {
        for (int i = 0; i < pendingQuestions.size(); i++) {
            if (pendingQuestions.get(i).callId.equals(callId)) {
                pendingQuestions.remove(i);
                selections.remove(callId);
                renderQuestions();
                return;
            }
        }
    }

    /** 把等待回答的提问渲染成输入框上方的卡片。 */
    private void renderQuestions() {
        questionBox.removeAllViews();
        if (pendingQuestions.isEmpty()) {
            questionBox.setVisibility(View.GONE);
            return;
        }
        questionBox.setVisibility(View.VISIBLE);

        for (final Model.Question batch : pendingQuestions) {
            Map<String, List<String>> chosen = selections.get(batch.callId);
            if (chosen == null) {
                chosen = new HashMap<>();
                selections.put(batch.callId, chosen);
            }
            final Map<String, List<String>> picked = chosen;

            for (final Model.Question.Item item : batch.items) {
                if (!item.header.isEmpty()) {
                    TextView header = new TextView(this);
                    header.setText(item.header);
                    header.setTextSize(11f);
                    header.setTextColor(getColor(R.color.text_secondary));
                    header.setPadding(0, dp(8), 0, dp(2));
                    questionBox.addView(header);
                }

                TextView text = new TextView(this);
                text.setText(item.question);
                text.setTextSize(15f);
                text.setTextColor(getColor(R.color.text_primary));
                text.setTypeface(null, Typeface.BOLD);
                questionBox.addView(text);

                if (!item.detail.isEmpty()) {
                    TextView detail = new TextView(this);
                    detail.setText(item.detail);
                    detail.setTextSize(12f);
                    detail.setTextColor(getColor(R.color.text_secondary));
                    questionBox.addView(detail);
                }

                List<String> current = picked.get(item.id);
                for (final Model.Question.Option option : item.options) {
                    boolean selected = current != null && current.contains(option.label);
                    MaterialButton button = new MaterialButton(this);
                    button.setAllCaps(false);
                    button.setTextSize(14f);
                    button.setText(selected ? "✓ " + option.label : option.label);
                    button.setOnClickListener(v -> {
                        List<String> values = picked.get(item.id);
                        if (values == null) {
                            values = new ArrayList<>();
                            picked.put(item.id, values);
                        }
                        if (item.multiSelect) {
                            if (values.contains(option.label)) {
                                values.remove(option.label);
                            } else {
                                values.add(option.label);
                            }
                        } else {
                            values.clear();
                            values.add(option.label);
                        }
                        renderQuestions();
                    });
                    questionBox.addView(button);
                }
            }

            MaterialButton submit = new MaterialButton(this);
            submit.setAllCaps(false);
            submit.setText("提交回答");
            submit.setOnClickListener(v -> submitAnswers(batch, picked));
            questionBox.addView(submit);

            MaterialButton skip = new MaterialButton(this);
            skip.setAllCaps(false);
            skip.setText("全部跳过");
            skip.setOnClickListener(v -> submitAnswers(batch, new HashMap<>()));
            questionBox.addView(skip);
        }
    }

    private void submitAnswers(final Model.Question batch, Map<String, List<String>> chosen) {
        final List<JSONObject> answers = new ArrayList<>();
        for (Model.Question.Item item : batch.items) {
            List<String> picked = chosen.get(item.id);
            answers.add(Api.answerItem(item.id, picked == null ? new ArrayList<>() : picked));
        }
        new Thread(() -> {
            try {
                api.answer(sessionId, answers);
                main.post(() -> {
                    removeQuestion(batch.callId);
                    Toast.makeText(this, "已提交", Toast.LENGTH_SHORT).show();
                    // 答案已交给电脑，继续等它的下一步（回答或下一个提问）
                    startPolling();
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "提交失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
            }
        }, "dsh-answer").start();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopPolling();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
