package io.github.weiwus.dshmobile;

import android.content.Context;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

/** 一个会话里的进度流：用户指令、助手输出、工具调用、状态行。 */
public class MessagesAdapter extends RecyclerView.Adapter<MessagesAdapter.VH> {

    private final List<Model.Msg> items = new ArrayList<>();
    private final int bubbleMaxWidth;

    public MessagesAdapter(Context context) {
        this.bubbleMaxWidth = (int) (context.getResources().getDisplayMetrics().widthPixels * 0.78f);
    }

    public void setAll(List<Model.Msg> messages) {
        items.clear();
        if (messages != null) {
            items.addAll(messages);
        }
        notifyDataSetChanged();
    }

    public void append(Model.Msg message) {
        items.add(message);
        notifyItemInserted(items.size() - 1);
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_message, parent, false);
        return new VH(view);
    }

    @Override
    public void onBindViewHolder(@NonNull VH holder, int position) {
        Model.Msg m = items.get(position);
        Context context = holder.itemView.getContext();

        holder.status.setVisibility(View.GONE);
        holder.toolBox.setVisibility(View.GONE);
        holder.bubble.setVisibility(View.GONE);

        if ("status".equals(m.role)) {
            holder.status.setVisibility(View.VISIBLE);
            holder.status.setText(m.text);
            return;
        }

        if ("tool".equals(m.role)) {
            holder.toolBox.setVisibility(View.VISIBLE);
            holder.toolName.setText(m.tool.isEmpty() ? "工具" : m.tool);
            holder.toolStatus.setText(m.toolStatus);
            holder.toolStatus.setVisibility(m.toolStatus.isEmpty() ? View.GONE : View.VISIBLE);
            return;
        }

        boolean user = "user".equals(m.role);
        holder.bubble.setVisibility(View.VISIBLE);
        holder.bubble.setText(m.text);
        holder.bubble.setBackgroundResource(user
                ? R.drawable.bg_bubble_user
                : R.drawable.bg_bubble_assistant);
        holder.bubble.setTextColor(context.getColor(user ? R.color.white : R.color.text_primary));
        holder.bubble.setMaxWidth(bubbleMaxWidth);

        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) holder.bubble.getLayoutParams();
        params.gravity = user ? Gravity.END : Gravity.START;
        holder.bubble.setLayoutParams(params);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static final class VH extends RecyclerView.ViewHolder {
        final TextView status;
        final LinearLayout toolBox;
        final TextView toolName;
        final TextView toolStatus;
        final TextView bubble;

        VH(@NonNull View itemView) {
            super(itemView);
            status = itemView.findViewById(R.id.tvStatus);
            toolBox = itemView.findViewById(R.id.toolBox);
            toolName = itemView.findViewById(R.id.tvToolName);
            toolStatus = itemView.findViewById(R.id.tvToolStatus);
            bubble = itemView.findViewById(R.id.tvBubble);
        }
    }
}
