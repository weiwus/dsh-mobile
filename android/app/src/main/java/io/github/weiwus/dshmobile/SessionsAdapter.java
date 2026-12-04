package io.github.weiwus.dshmobile;

import android.graphics.Color;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 会话列表。 */
public class SessionsAdapter extends RecyclerView.Adapter<SessionsAdapter.VH> {

    public interface OnPick {
        void onPick(Model.Session session);
    }

    private final List<Model.Session> items = new ArrayList<>();
    private final OnPick onPick;
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);

    public SessionsAdapter(OnPick onPick) {
        this.onPick = onPick;
    }

    public void submit(List<Model.Session> sessions) {
        items.clear();
        if (sessions != null) {
            items.addAll(sessions);
        }
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_session, parent, false);
        return new VH(view);
    }

    @Override
    public void onBindViewHolder(@NonNull VH holder, int position) {
        Model.Session s = items.get(position);
        holder.title.setText(s.title.isEmpty() ? "（未命名会话）" : s.title);
        holder.workspace.setText(s.workspace.isEmpty() ? s.id : s.workspace);
        holder.preview.setText(s.preview);
        holder.preview.setVisibility(s.preview.isEmpty() ? View.GONE : View.VISIBLE);
        holder.time.setText(s.updatedAt > 0
                ? timeFormat.format(new Date(s.updatedAt))
                : "");

        int label;
        int color;
        switch (s.status) {
            case "running":
                label = R.string.status_running;
                color = holder.itemView.getContext().getColor(R.color.success);
                break;
            case "waiting":
                label = R.string.status_waiting;
                color = holder.itemView.getContext().getColor(R.color.warning);
                break;
            case "error":
                label = R.string.status_error;
                color = holder.itemView.getContext().getColor(R.color.danger);
                break;
            default:
                label = R.string.status_idle;
                color = holder.itemView.getContext().getColor(R.color.text_secondary);
                break;
        }
        holder.chip.setText(label);
        holder.chip.setTextColor(color);
        holder.chip.setBackgroundTintList(android.content.res.ColorStateList.valueOf(withAlpha(color)));

        holder.itemView.setOnClickListener(v -> {
            if (onPick != null) {
                onPick.onPick(s);
            }
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    private static int withAlpha(int color) {
        return Color.argb(28, Color.red(color), Color.green(color), Color.blue(color));
    }

    static final class VH extends RecyclerView.ViewHolder {
        final TextView title;
        final TextView chip;
        final TextView workspace;
        final TextView preview;
        final TextView time;

        VH(@NonNull View itemView) {
            super(itemView);
            title = itemView.findViewById(R.id.tvTitle);
            chip = itemView.findViewById(R.id.tvChip);
            workspace = itemView.findViewById(R.id.tvWorkspace);
            preview = itemView.findViewById(R.id.tvPreview);
            time = itemView.findViewById(R.id.tvTime);
        }
    }
}
