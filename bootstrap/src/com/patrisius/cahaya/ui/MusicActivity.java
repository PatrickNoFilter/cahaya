package com.patrisius.cahaya.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

/** v1.46.0: Cahaya's built-in music screen — search YouTube for
 *  songs and play them through MusicService (the foreground
 *  service in its own process, so music survives the display
 *  sleeping and the main app being killed). The Music sidebar
 *  tile opens this instead of Irama. Back leaves the screen but
 *  the music keeps playing; the notification controls it. */
public class MusicActivity extends Activity {
    private EditText queryInput;
    private TextView statusView;
    private TextView nowTitle;
    private TextView nowArtist;
    private Button playPauseBtn;
    private ListView resultsView;
    private ArrayAdapter<MusicTrack> adapter;
    private java.util.List<MusicTrack> results = new java.util.ArrayList<>();
    private final java.util.concurrent.ExecutorService worker =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final android.os.Handler main =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean searching = false;
    private String currentState = "stopped";

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            if (intent == null) return;
            currentState = intent.getStringExtra(MusicService.EXTRA_STATE);
            String title = intent.getStringExtra(MusicService.EXTRA_TITLE);
            String artist = intent.getStringExtra(MusicService.EXTRA_ARTIST);
            if (title != null) nowTitle.setText(title);
            if (artist != null) nowArtist.setText(artist);
            updatePlayPause();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121212"));
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        TextView header = new TextView(this);
        header.setText("Music");
        header.setTextSize(26);
        header.setTextColor(Color.WHITE);
        header.setPadding(0, 0, 0, dp(12));
        root.addView(header);

        // Search row.
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        queryInput = new EditText(this);
        queryInput.setHint("Search songs…");
        queryInput.setTextColor(Color.WHITE);
        queryInput.setHintTextColor(Color.GRAY);
        queryInput.setSingleLine(true);
        queryInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        queryInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                runSearch();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        searchRow.addView(queryInput, qlp);
        Button searchBtn = new Button(this);
        searchBtn.setText("Search");
        searchBtn.setOnClickListener(v -> runSearch());
        searchRow.addView(searchBtn);
        root.addView(searchRow);

        statusView = new TextView(this);
        statusView.setText("Type a song or artist, then Search.");
        statusView.setTextColor(Color.GRAY);
        statusView.setPadding(0, dp(8), 0, dp(8));
        root.addView(statusView);

        // Results.
        resultsView = new ListView(this);
        adapter = new ArrayAdapter<MusicTrack>(this,
                android.R.layout.simple_list_item_2,
                android.R.id.text1, results) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                MusicTrack t = getItem(position);
                TextView line1 = v.findViewById(android.R.id.text1);
                TextView line2 = v.findViewById(android.R.id.text2);
                line1.setText(t.title);
                line1.setTextColor(Color.WHITE);
                line1.setTextSize(18);
                String sub = t.artist;
                String dur = t.durationText();
                if (!dur.isEmpty()) sub = sub.isEmpty() ? dur : sub + " • " + dur;
                line2.setText(sub);
                line2.setTextColor(Color.parseColor("#B0B5BA"));
                line2.setTextSize(14);
                return v;
            }
        };
        resultsView.setAdapter(adapter);
        resultsView.setOnItemClickListener((parent, view, position, id) -> {
            MusicTrack t = results.get(position);
            playQueue(position);
            Toast.makeText(this, "Loading " + t.title + "…",
                    Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(resultsView, rlp);

        // Now-playing bar.
        LinearLayout nowBar = new LinearLayout(this);
        nowBar.setOrientation(LinearLayout.HORIZONTAL);
        nowBar.setGravity(Gravity.CENTER_VERTICAL);
        nowBar.setPadding(0, dp(12), 0, 0);
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        nowTitle = new TextView(this);
        nowTitle.setText("Nothing playing");
        nowTitle.setTextColor(Color.WHITE);
        nowTitle.setTextSize(16);
        nowArtist = new TextView(this);
        nowArtist.setText("");
        nowArtist.setTextColor(Color.parseColor("#B0B5BA"));
        nowArtist.setTextSize(14);
        info.addView(nowTitle);
        info.addView(nowArtist);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nowBar.addView(info, ilp);
        Button prevBtn = new Button(this);
        prevBtn.setText("⏮");
        prevBtn.setOnClickListener(v -> sendAction(MusicService.ACTION_PREV));
        nowBar.addView(prevBtn);
        playPauseBtn = new Button(this);
        playPauseBtn.setText("⏯");
        playPauseBtn.setOnClickListener(v -> sendAction(MusicService.ACTION_TOGGLE));
        nowBar.addView(playPauseBtn);
        Button nextBtn = new Button(this);
        nextBtn.setText("⏭");
        nextBtn.setOnClickListener(v -> sendAction(MusicService.ACTION_NEXT));
        nowBar.addView(nextBtn);
        root.addView(nowBar);

        setContentView(root);
        registerReceiver(stateReceiver,
                new IntentFilter(MusicService.BROADCAST_STATE));
        maybeAskBatteryWhitelist();
    }

    private void updatePlayPause() {
        playPauseBtn.setText("playing".equals(currentState) ? "⏸" : "▶");
    }

    private void runSearch() {
        String q = queryInput.getText().toString().trim();
        if (q.isEmpty()) return;
        if (searching) return;
        searching = true;
        statusView.setText("Searching…");
        worker.execute(() -> {
            java.util.List<MusicTrack> found =
                    MusicSearch.search(MusicActivity.this, q, 10);
            main.post(() -> {
                searching = false;
                results.clear();
                results.addAll(found);
                adapter.notifyDataSetChanged();
                statusView.setText(found.isEmpty()
                        ? "No results for \"" + q + "\"."
                        : found.size() + " result" + (found.size() == 1 ? "" : "s")
                                + " — tap one to play.");
                if (!found.isEmpty()) resultsView.requestFocus();
            });
        });
    }

    private void playQueue(int index) {
        Intent i = new Intent(this, MusicService.class);
        i.setAction(MusicService.ACTION_PLAY_QUEUE);
        i.putParcelableArrayListExtra(MusicService.EXTRA_QUEUE,
                new java.util.ArrayList<>(results));
        i.putExtra(MusicService.EXTRA_INDEX_START, index);
        startService(i);
    }

    private void sendAction(String action) {
        Intent i = new Intent(this, MusicService.class);
        i.setAction(action);
        startService(i);
    }

    /** One-time prompt: the music service survives sleep best
     *  when the system leaves Cahaya out of Doze. The box was
     *  already whitelisted by dumpsys (2026-11-12); this only
     *  fires if that ever lapses. */
    private void maybeAskBatteryWhitelist() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            android.content.SharedPreferences prefs = getSharedPreferences(
                    "cahaya_settings", MODE_PRIVATE);
            if (prefs.getBoolean("music_whitelist_asked", false)) return;
            prefs.edit().putBoolean("music_whitelist_asked", true).apply();
            new AlertDialog.Builder(this)
                    .setTitle("Keep music playing when the TV sleeps?")
                    .setMessage("Allow Cahaya to ignore battery optimisation "
                            + "so music keeps playing when the display is off.")
                    .setPositiveButton("Allow", (d, w) -> {
                        Intent i = new Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        i.setData(android.net.Uri.parse("package:" + getPackageName()));
                        try { startActivity(i); } catch (Throwable ignored) {}
                    })
                    .setNegativeButton("Not now", null)
                    .show();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(stateReceiver); } catch (Throwable ignored) {}
        worker.shutdownNow();
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
