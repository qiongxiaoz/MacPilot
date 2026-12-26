package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;
import static io.github.kisara115522.diverelay.MainActivity.*;

import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** In-memory, bounded history. A ListView lays out only visible messages. */
final class VoiceMessages extends BaseAdapter {
    static final int LIMIT = 60, LENGTH = 4000;
    static final class Message {
        final boolean user;
        final String text;
        Message(JSONObject data) throws JSONException {
            String role = data.getString("role");
            user = "user".equals(role);
            if ((!user && !"assistant".equals(role)) || !(data.get("text") instanceof String raw))
                throw new IllegalArgumentException("unexpected voice message");
            text = raw.length() > LENGTH && raw.codePointCount(0, raw.length()) > LENGTH
                    ? raw.substring(0,raw.offsetByCodePoints(0,LENGTH)) : raw;
        }
    }

    static List<Message> parse(JSONArray array) throws JSONException {
        List<Message> result = new ArrayList<>();
        for (int i = Math.max(0,array.length()-LIMIT); i < array.length(); i++)
            result.add(new Message(array.getJSONObject(i)));
        return result;
    }

    private final ArrayList<Message> messages = new ArrayList<>();
    void replace(List<Message> replacement) {
        messages.clear();
        messages.addAll(replacement.subList(Math.max(0,replacement.size()-LIMIT),replacement.size()));
        notifyDataSetChanged();
    }
    void append(Message entry) {
        if (messages.size() == LIMIT) messages.remove(0);
        messages.add(entry);
        notifyDataSetChanged();
    }
    void clear() {
        messages.clear();
        notifyDataSetInvalidated();
    }
    @Override public int getCount() { return messages.size(); }
    @Override public Message getItem(int index) { return messages.get(index); }
    @Override public long getItemId(int index) { return index; }
    @Override public View getView(int index, View old, ViewGroup parent) {
        TextView view = old instanceof TextView v ? v : new TextView(parent.getContext());
        int pad = Math.round(12 * parent.getResources().getDisplayMetrics().density);
        view.setPadding(pad,pad,pad,pad);
        view.setTextSize(15);
        view.setSaveEnabled(false);
        Message entry = getItem(index);
        view.setTextColor(entry.user ? MINT : WHITE);
        view.setText((entry.user ? tr("我") : "Codex") + "\n" + entry.text);
        return view;
    }
}
