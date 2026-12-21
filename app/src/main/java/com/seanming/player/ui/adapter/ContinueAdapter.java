package com.seanming.player.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.seanming.player.R;
import com.seanming.player.data.HistoryRecord;
import com.seanming.player.util.ImageUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 首页「继续观看」横向卡片适配器 */
public class ContinueAdapter extends RecyclerView.Adapter<ContinueAdapter.VH> {

    public interface OnItemClickListener {
        void onClick(HistoryRecord record);
        void onLongClick(HistoryRecord record);
    }

    private final List<HistoryRecord> items = new ArrayList<>();
    private OnItemClickListener listener;

    public void setOnItemClickListener(OnItemClickListener l) { this.listener = l; }

    public void submit(List<HistoryRecord> list) {
        items.clear();
        if (list != null) items.addAll(list);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_continue, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        HistoryRecord r = items.get(position);
        h.name.setText(r.vodName == null ? "" : r.vodName);
        h.episode.setText(r.episodeName == null ? "" : r.episodeName);
        ImageUtil.loadPoster(h.poster, r.vodPic);
        int pct = 0;
        if (r.duration > 0) {
            pct = (int) Math.max(0, Math.min(100, r.position * 100 / r.duration));
        }
        h.progress.setProgress(pct);
        h.progressText.setText(formatTime(r.position) + (r.duration > 0
                ? " / " + formatTime(r.duration) : "  ·  " + pct + "%"));
        h.itemView.setOnClickListener(v -> { if (listener != null) listener.onClick(r); });
        h.itemView.setOnLongClickListener(v -> {
            if (listener != null) listener.onLongClick(r);
            return true;
        });
        h.itemView.setOnFocusChangeListener((view, hasFocus) -> {
            view.animate().scaleX(hasFocus ? 1.05f : 1.0f)
                    .scaleY(hasFocus ? 1.05f : 1.0f).setDuration(120).start();
        });
    }

    @Override
    public int getItemCount() { return items.size(); }

    private static String formatTime(long ms) {
        long total = ms / 1000;
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        if (h > 0) return String.format(Locale.getDefault(), "%d:%02d:%02d", h, m, s);
        return String.format(Locale.getDefault(), "%02d:%02d", m, s);
    }

    static class VH extends RecyclerView.ViewHolder {
        ImageView poster;
        TextView name, episode, progressText;
        ProgressBar progress;
        VH(View v) {
            super(v);
            poster = v.findViewById(R.id.ivPoster);
            name = v.findViewById(R.id.tvName);
            episode = v.findViewById(R.id.tvEpisode);
            progress = v.findViewById(R.id.pbProgress);
            progressText = v.findViewById(R.id.tvProgress);
        }
    }
}
