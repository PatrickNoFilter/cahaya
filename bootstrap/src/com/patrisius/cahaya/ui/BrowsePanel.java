package com.patrisius.cahaya.ui;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.patrisius.cahaya.addon.CatalogItem;
import com.patrisius.cahaya.jsrunner.JsScraperRunner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** v1.47.1: MovieBox-style filter/browse panel, embedded as the
 *  "Browse" sub-tab of the Search screen (the standalone Browse
 *  sidebar tab did not fit — the 7th item fell off the sidebar).
 *  Genre + country + year + sort chips, backed by MovieBox's own
 *  /wefeed-mobile-bff/subject-api/list (POST) via the provider's
 *  getFilteredList(). Sort values probed live 2026-11-22:
 *  Trending = "ForYou", Latest = "Latest", Top Rated = "Rating".
 *  Decade year chips (2010s/2000s/1990s/1980s/Other) have no server
 *  equivalent — the API only takes a single year — so they fetch with
 *  year="" and filter client-side on the item year. */
public class BrowsePanel {

    private static final String[] GENRES = {"All", "Action", "Adventure", "Animation",
            "Biography", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy",
            "History", "Horror", "Mystery", "Romance", "Sci-Fi", "Thriller", "War", "Western"};
    private static final String[] COUNTRIES = {"All", "United Kingdom", "Korea", "Japan",
            "Bangladesh", "China", "Egypt", "France", "Germany", "India", "Indonesia",
            "United States", "Taiwan"};
    private static final String[] YEARS = {"All", "2026", "2025", "2024", "2023", "2022",
            "2021", "2020", "2010s", "2000s", "1990s", "1980s", "Other"};
    private static final String[] SORTS = {"Trending", "Latest", "Top Rated"};
    private static final String[] SORT_VALUES = {"ForYou", "Latest", "Rating"};

    private interface ChipListener {
        void onSelected(int index, String value);
    }

    private final Activity activity;
    private final LinearLayout root;

    private String type = "series";
    private String genre = "";
    private String country = "";
    private String yearSel = "";
    private String sortApi = "ForYou";

    private int page = 1;
    private boolean loading = false;
    // v1.48.4: fetch generation — bumped on every filter change so
    // a slow response for an older chip state is dropped instead
    // of overwriting the grid (2026-12-02: the 2026 chip showed
    // the previous no-year response because loadPage() no-opped
    // while that fetch was in flight). Same pattern as the Search
    // screen's searchSeq.
    private int loadGen = 0;
    private boolean hasMore = true;
    private int decadeRetries = 0;
    private boolean alive = true;

    private final List<CatalogItem> items = new ArrayList<>();
    private GridView grid;
    private BrowseAdapter adapter;
    private TextView statusView;
    private int numCols;
    private int spacingPx;
    private int posterHeightPx;

    private ExecutorService imgIo;
    private LruCache<String, Bitmap> memCache;
    private Handler main;

    public BrowsePanel(Activity activity) {
        this.activity = activity;
        main = new Handler(Looper.getMainLooper());
        imgIo = Executors.newFixedThreadPool(4);
        int cacheBytes = (int) (Runtime.getRuntime().maxMemory() / 8);
        memCache = new LruCache<String, Bitmap>(cacheBytes) {
            @Override
            protected int sizeOf(String k, Bitmap v) {
                return v.getByteCount();
            }
        };

        android.util.DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int widthPx = dm.widthPixels;
        int widthDp = Math.round(widthPx / dm.density);
        // v1.47.3: one more column on TV so posters read smaller
        // (box 960dp went 5 -> 6 across).
        numCols = widthDp >= 1200 ? 7 : widthDp >= 900 ? 6 : widthDp >= 700 ? 5 : 3;
        int padPx = dp(16);
        spacingPx = dp(12);
        int colWpx = (widthPx - padPx * 2 - spacingPx * (numCols - 1)) / numCols;
        posterHeightPx = colWpx * 3 / 2;

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);

        root.addView(makeChipRow(new String[]{"Series", "Movies"}, 0, (idx, val) -> {
            type = idx == 0 ? "series" : "movie";
            resetAndReload();
        }));
        root.addView(makeChipRow(GENRES, 0, (idx, val) -> {
            genre = idx == 0 ? "" : val;
            resetAndReload();
        }));
        root.addView(makeChipRow(COUNTRIES, 0, (idx, val) -> {
            country = idx == 0 ? "" : val;
            resetAndReload();
        }));
        root.addView(makeChipRow(YEARS, 0, (idx, val) -> {
            yearSel = idx == 0 ? "" : val;
            resetAndReload();
        }));
        root.addView(makeChipRow(SORTS, 0, (idx, val) -> {
            sortApi = SORT_VALUES[idx];
            resetAndReload();
        }));

        statusView = new TextView(activity);
        statusView.setTextColor(Color.parseColor("#9AA0A6"));
        statusView.setTextSize(14);
        statusView.setPadding(0, dp(8), 0, dp(8));
        root.addView(statusView);

        grid = new GridView(activity);
        grid.setNumColumns(numCols);
        grid.setHorizontalSpacing(spacingPx);
        grid.setVerticalSpacing(spacingPx);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0x40FFFFFF));
        adapter = new BrowseAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> openDetails(items.get(pos)));
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView v, int s) {
            }

            @Override
            public void onScroll(AbsListView v, int first, int visible, int total) {
                if (total > 0 && first + visible >= total - 2) loadPage();
            }
        });
        // v1.47.3: the poster height above was computed from the full
        // screen width, but the grid only gets the content area
        // (screen minus the 280dp sidebar) — so posters came out
        // taller than 2:3 and cropped at the sides. Once the grid is
        // measured, recompute from its real width and rebind.
        grid.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        int gw = grid.getWidth();
                        if (gw > 0) {
                            int cw = (gw - (numCols - 1) * spacingPx) / numCols;
                            int h = cw * 3 / 2;
                            if (h > 0 && h != posterHeightPx) {
                                posterHeightPx = h;
                                adapter.notifyDataSetChanged();
                            }
                            grid.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        }
                    }
                });
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(grid, glp);

        this.root = root;
        loadPage();
    }

    public View getView() {
        return root;
    }

    public void destroy() {
        alive = false;
        imgIo.shutdownNow();
    }

    private void resetAndReload() {
        loadGen++;
        loading = false;
        page = 1;
        hasMore = true;
        decadeRetries = 0;
        items.clear();
        adapter.notifyDataSetChanged();
        loadPage();
    }

    private static boolean isDecade(String y) {
        return "2010s".equals(y) || "2000s".equals(y) || "1990s".equals(y)
                || "1980s".equals(y) || "Other".equals(y);
    }

    private static boolean matchDecade(int yr, String sel) {
        switch (sel) {
            case "2010s":
                return yr >= 2010 && yr <= 2019;
            case "2000s":
                return yr >= 2000 && yr <= 2009;
            case "1990s":
                return yr >= 1990 && yr <= 1999;
            case "1980s":
                return yr >= 1980 && yr <= 1989;
            case "Other":
                return yr > 0 && yr < 1980;
            default:
                return true;
        }
    }

    private void loadPage() {
        if (loading || !hasMore) return;
        loading = true;
        final int gen = loadGen;
        statusView.setText("Loading…");
        String channelId = "series".equals(type) ? "2" : "1";
        String apiYear = isDecade(yearSel) ? "" : yearSel;
        int pp = isDecade(yearSel) ? 40 : 20;
        final String decadeSel = yearSel;
        new JsScraperRunner(activity, JsScraperRunner.PROVIDER_MOVIEBOX)
                .runFilteredList(channelId, country, apiYear, genre, sortApi, page, pp,
                        new JsScraperRunner.HomeRowsCallback() {
                            @Override
                            public void onResult(String json) {
                                if (!alive || gen != loadGen) return;
                                loading = false;
                                int added = 0;
                                try {
                                    JSONArray arr = new JSONArray(json);
                                    int rawCount = arr.length();
                                    for (int k = 0; k < arr.length(); k++) {
                                        JSONObject it = arr.optJSONObject(k);
                                        if (it == null) continue;
                                        String title = it.optString("title", "");
                                        if (title.isEmpty()) continue;
                                        int yr = it.optInt("year", 0);
                                        if (isDecade(decadeSel) && !matchDecade(yr, decadeSel)) continue;
                                        String sid = it.optString("subjectId", "");
                                        String tp = it.optString("type", "series");
                                        String poster = it.optString("poster", "");
                                        String desc = it.optString("desc", "");
                                        String g = it.optString("genre", "");
                                        String rating = it.optString("rating", "");
                                        int eps = it.optInt("episodes", 0);
                                        items.add(new CatalogItem("browse_moviebox_" + sid, tp, title, poster,
                                                desc.isEmpty() ? null : desc,
                                                g.isEmpty() ? null : g,
                                                rating.isEmpty() ? null : rating,
                                                yr, eps));
                                        added++;
                                    }
                                    hasMore = rawCount >= pp;
                                    page++;
                                } catch (Exception e) {
                                    statusView.setText("Couldn't parse results");
                                    return;
                                }
                                adapter.notifyDataSetChanged();
                                statusView.setText(items.isEmpty() ? "No results" : items.size() + " results");
                                // A decade filter can empty a whole batch —
                                // pull the next page instead of showing nothing.
                                if (isDecade(decadeSel) && added == 0 && hasMore && decadeRetries < 3) {
                                    decadeRetries++;
                                    loadPage();
                                }
                            }

                            @Override
                            public void onError(String message) {
                                if (!alive || gen != loadGen) return;
                                loading = false;
                                statusView.setText("Couldn't load: " + message);
                            }
                        });
    }

    private void openDetails(CatalogItem item) {
        Intent i = new Intent(activity, DetailsActivity.class);
        i.putExtra("id", item.id);
        i.putExtra("type", item.type);
        try {
            JSONObject mb = new JSONObject();
            mb.put("name", item.name);
            mb.put("poster", item.poster);
            mb.put("desc", item.mbDesc);
            mb.put("year", item.mbYear > 0 ? String.valueOf(item.mbYear) : "");
            mb.put("genres", item.mbGenres);
            mb.put("rating", item.mbRating);
            mb.put("episodes", item.mbEpisodes);
            i.putExtra("mb_meta", mb.toString());
        } catch (Exception ignored) {
        }
        activity.startActivity(i);
    }

    private HorizontalScrollView makeChipRow(String[] options, int initialSel, ChipListener listener) {
        HorizontalScrollView hsv = new HorizontalScrollView(activity);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(4);
        hsv.setLayoutParams(hlp);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final List<TextView> chips = new ArrayList<>();
        final int[] sel = {initialSel};
        for (int i = 0; i < options.length; i++) {
            final int idx = i;
            TextView chip = new TextView(activity);
            chip.setText(options[i]);
            chip.setTextSize(12);
            chip.setTextColor(Color.WHITE);
            chip.setPadding(dp(8), dp(5), dp(8), dp(5));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(4), 0);
            chip.setLayoutParams(lp);
            chip.setFocusable(true);
            chip.setClickable(true);
            chip.setSingleLine(true);
            boolean isSel = (i == initialSel);
            chip.setTag(isSel);
            paintChip(chip, isSel, false);
            chip.setOnFocusChangeListener((v, hasFocus) ->
                    paintChip(chip, (Boolean) chip.getTag(), hasFocus));
            chip.setOnClickListener(v -> {
                if (sel[0] == idx) return;
                sel[0] = idx;
                for (int j = 0; j < chips.size(); j++) {
                    chips.get(j).setTag(j == idx);
                    paintChip(chips.get(j), j == idx, chips.get(j).isFocused());
                }
                listener.onSelected(idx, options[idx]);
            });
            chips.add(chip);
            row.addView(chip);
        }
        hsv.addView(row);
        return hsv;
    }

    private void paintChip(TextView chip, boolean selected, boolean focused) {
        int bg;
        if (selected) bg = focused ? 0xFF43A047 : 0xFF2E7D32;
        else bg = focused ? 0xFF4A4D55 : 0xFF2A2D34;
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(10));
        chip.setBackground(d);
    }

    private void loadPoster(String url, ImageView into) {
        if (url == null || url.isEmpty()) return;
        Bitmap cached = memCache.get(url);
        if (cached != null) {
            into.setImageBitmap(cached);
            return;
        }
        into.setTag(url);
        imgIo.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "Cahaya/0.7.0 (Android TV)");
                InputStream in = c.getInputStream();
                final Bitmap bmp = PosterUtil.decodeSampled(in, 960);
                in.close();
                if (bmp != null) memCache.put(url, bmp);
                main.post(() -> {
                    if (url.equals(into.getTag())) into.setImageBitmap(bmp);
                });
            } catch (Exception ignored) {
                // leave placeholder
            }
        });
    }

    private static class ViewHolder {
        final ImageView poster;
        final TextView title;

        ViewHolder(ImageView poster, TextView title) {
            this.poster = poster;
            this.title = title;
        }
    }

    private class BrowseAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int p) {
            return items.get(p);
        }

        @Override
        public long getItemId(int p) {
            return p;
        }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView poster;
            TextView title;
            // v1.47.3: derive the poster height from the grid's real
            // width so cells are a true 2:3 (the constructor's
            // full-screen estimate is only a fallback).
            int h = posterHeightPx;
            int gw = parent.getWidth();
            if (gw > 0) {
                int cw = (gw - (numCols - 1) * spacingPx) / numCols;
                if (cw > 0) h = cw * 3 / 2;
            }
            if (convertView == null) {
                cell = new LinearLayout(activity);
                cell.setOrientation(LinearLayout.VERTICAL);
                poster = new ImageView(activity);
                poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
                poster.setBackgroundColor(0xFF1E1E1E);
                poster.setLayoutParams(new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, h));
                cell.addView(poster);
                title = new TextView(activity);
                title.setTextColor(Color.WHITE);
                title.setTextSize(14);
                title.setMaxLines(2);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                title.setPadding(0, dp(4), 0, 0);
                cell.addView(title);
                cell.setTag(new ViewHolder(poster, title));
            } else {
                cell = (LinearLayout) convertView;
                ViewHolder hld = (ViewHolder) cell.getTag();
                poster = hld.poster;
                title = hld.title;
                ViewGroup.LayoutParams plp = poster.getLayoutParams();
                if (plp.height != h) {
                    plp.height = h;
                    poster.setLayoutParams(plp);
                }
            }
            CatalogItem it = items.get(pos);
            title.setText(it.name);
            poster.setImageResource(android.R.color.transparent);
            loadPoster(it.poster, poster);
            return cell;
        }
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
