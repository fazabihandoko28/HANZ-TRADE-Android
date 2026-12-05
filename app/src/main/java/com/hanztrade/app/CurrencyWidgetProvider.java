package com.hanztrade.app;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class CurrencyWidgetProvider extends AppWidgetProvider {
    public static final String ACTION_REFRESH = "com.hanztrade.app.REFRESH_WIDGET";
    private static final String DATA_ROOT =
            "https://raw.githubusercontent.com/fazabihandoko28/HANZ-TRADE-Android/main/public/";
    private static final DateTimeFormatter DATA_TIME =
            DateTimeFormatter.ofPattern("dd MMM HH:mm", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private static final String PREFS = "hanz_widget_cache";
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final ExecutorService FETCH_EXECUTOR = Executors.newFixedThreadPool(5);
    private static final long FETCH_TIMEOUT_MS = 7600;
    private static final String NEWS_FEED = "https://www.coindesk.com/arc/outboundfeeds/rss/";
    private static final long NEWS_MAX_AGE_SECONDS = 24 * 60 * 60;
    private static final Pattern BTC_TOPIC = Pattern.compile("\\b(bitcoin|btc)\\b");
    private static final Pattern NEWS_CATALYST = Pattern.compile(
            "\\b(liquidat\\w*|quantum|cryptograph\\w*|etf|outflows?|inflows?|fed|fomc|"
                    + "inflation|interest rates?|payrolls?|hack\\w*|regulat\\w*|sec|tariffs?)\\b");

    private record BtcNews(String text, Uri source) {}

    private static final int GREEN = Color.rgb(45, 196, 125);
    private static final int RED = Color.rgb(255, 92, 106);
    private static final int NEUTRAL = Color.rgb(145, 160, 182);

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        if (appWidgetIds.length == 0) return;

        // Render cached values immediately so Android never leaves the XML placeholder
        // on the home screen while network calls are running.
        RemoteViews loading = baseViews(context);
        applyCached(context, loading);
        loading.setTextViewText(R.id.widgetStatus, "Refreshing market data…");
        loading.setTextViewText(R.id.widgetLastCheck, "Using saved prices until update completes");
        manager.updateAppWidget(appWidgetIds, loading);

        PendingResult pending = goAsync();
        try {
            EXECUTOR.execute(() -> {
                try {
                    RemoteViews views;
                    try {
                        views = fetchViews(context);
                    } catch (RuntimeException failure) {
                        // Keep the widget usable even if rendering or parsing fails.
                        views = baseViews(context);
                        applyCached(context, views);
                        views.setTextViewText(R.id.widgetStatus, "Refresh failed");
                        views.setTextViewText(R.id.widgetLastCheck,
                                "Saved prices shown · Tap ↻ to retry");
                    }
                    manager.updateAppWidget(appWidgetIds, views);
                } finally {
                    if (pending != null) pending.finish();
                }
            });
        } catch (RuntimeException rejected) {
            try {
                loading.setTextViewText(R.id.widgetStatus, "Refresh could not start");
                loading.setTextViewText(R.id.widgetLastCheck, "Tap ↻ to retry");
                manager.updateAppWidget(appWidgetIds, loading);
            } finally {
                if (pending != null) pending.finish();
            }
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (ACTION_REFRESH.equals(intent.getAction())) {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, CurrencyWidgetProvider.class));
            onUpdate(context, manager, ids);
        }
    }

    private RemoteViews fetchViews(Context context) {
        RemoteViews views = baseViews(context);
        applyCached(context, views);
        var cache = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String marketDate = cache.getString("market_data_time", "");
        String ihsgDate = cache.getString("ihsg_date", "");
        String marketStatus = "CACHED";
        String ihsgStatus = "CACHED";
        String btcStatus = "CACHED";
        String forecastStatus = "—";

        Future<JSONObject> marketRequest = FETCH_EXECUTOR.submit(
                () -> getJson(DATA_ROOT + "widget-data.json"));
        Future<JSONObject> ihsgRequest = FETCH_EXECUTOR.submit(
                () -> getJson(DATA_ROOT + "ihsg.json"));
        Future<JSONObject> btcRequest = FETCH_EXECUTOR.submit(() -> getJson(
                "https://api.coingecko.com/api/v3/simple/price?ids=bitcoin&vs_currencies=usd&include_24hr_change=true"));
        Future<JSONObject> historyRequest = FETCH_EXECUTOR.submit(() -> getJson(
                "https://api.coingecko.com/api/v3/coins/bitcoin/market_chart?vs_currency=usd&days=90"));
        Future<BtcNews> newsRequest = FETCH_EXECUTOR.submit(CurrencyWidgetProvider::fetchBtcNews);
        long fetchDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FETCH_TIMEOUT_MS);

        try {
            JSONObject root = awaitResult(marketRequest, fetchDeadline);
            if (root == null || !root.getBoolean("ok")) throw new IllegalStateException("Market feed unavailable");
            Instant snapshot = Instant.parse(root.getString("updated"));
            if (!marketDate.isEmpty() && snapshot.isBefore(Instant.parse(marketDate))) {
                throw new IllegalStateException("Older market snapshot");
            }
            JSONObject usd = root.getJSONObject("usd_idr");
            JSONObject aed = root.getJSONObject("aed_idr");
            JSONObject uaeGold = root.getJSONObject("uae_gold_24k");
            JSONObject antam = root.getJSONObject("antam_gold_1g");
            setMarket(views, R.id.usdIdrValue, R.id.usdIdrChange, usd, "Rp ", 0, context, "usd");
            setMarket(views, R.id.aedIdrValue, R.id.aedIdrChange, aed, "Rp ", 0, context, "aed");
            setMarket(views, R.id.uaeGoldValue, R.id.uaeGoldChange, uaeGold, "AED ", 2, context, "uae_gold");
            setMarket(views, R.id.antamValue, R.id.antamChange, antam, "Rp ", 0, context, "antam");
            String candidates = candidateText(root.optJSONArray("bei_candidates"));
            views.setTextViewText(R.id.beiCandidates, candidates);
            marketDate = snapshot.toString();
            boolean tooOld = snapshot.isBefore(Instant.now().minusSeconds(3 * 60 * 60));
            marketStatus = tooOld ? "STALE" : (root.optBoolean("partial") ? "PARTIAL" : "OK");
            cache.edit().putString("candidates", candidates)
                    .putString("market_data_time", marketDate).apply();
        } catch (Exception ignored) {
            marketStatus = "CACHED";
        }

        try {
            JSONObject index = awaitResult(ihsgRequest, fetchDeadline);
            if (index == null) throw new IllegalStateException("IHSG feed unavailable");
            LocalDate date = LocalDate.parse(index.getString("market_date"));
            double close = index.getDouble("close");
            double change = index.getDouble("change_pct");
            if (!Double.isFinite(close) || close <= 0 || !Double.isFinite(change)
                    || (!ihsgDate.isEmpty() && date.isBefore(LocalDate.parse(ihsgDate)))) {
                throw new IllegalStateException("Invalid or older IHSG snapshot");
            }
            JSONObject quote = new JSONObject().put("price", close).put("change_pct", change);
            setMarket(views, R.id.ihsgValue, R.id.ihsgChange, quote, "", 2, context, "ihsg");
            ihsgDate = date.toString();
            ihsgStatus = index.optBoolean("stale") ? "STALE" : "OK";
            cache.edit().putString("ihsg_date", ihsgDate).apply();
        } catch (Exception ignored) {
            ihsgStatus = "CACHED";
        }

        JSONObject btc = null;
        try {
            JSONObject root = awaitResult(btcRequest, fetchDeadline);
            if (root == null) throw new IllegalStateException("BTC feed unavailable");
            btc = root.getJSONObject("bitcoin");
            double price = btc.getDouble("usd");
            double change = btc.getDouble("usd_24h_change");
            if (!Double.isFinite(price) || price <= 0 || !Double.isFinite(change)) {
                throw new IllegalStateException("Invalid BTC quote");
            }
            JSONObject quote = new JSONObject().put("price", price).put("change_pct", change);
            setMarket(views, R.id.btcUsdValue, R.id.btcUsdChange, quote, "$", 0, context, "btc");
            btcStatus = "LIVE";
        } catch (Exception ignored) {
            btcStatus = "CACHED";
        }

        String forecast;
        try {
            JSONObject history = awaitResult(historyRequest, fetchDeadline);
            if (history == null || btc == null) throw new IllegalStateException("BTC forecast feed unavailable");
            forecast = btcForecast(history.getJSONArray("prices"), btc.getDouble("usd"));
            forecastStatus = "OK";
        } catch (Exception ignored) {
            forecast = "BTC estimate unavailable";
            forecastStatus = "UNAVAILABLE";
        }

        BtcNews news = awaitResult(newsRequest, fetchDeadline);
        views.setTextViewText(R.id.btcForecast, forecast + "\nDampak Berita BTC · "
                + (news == null ? "Sumber berita tidak tersedia" : news.text()));
        if (news != null && news.source() != null) {
            Intent article = new Intent(Intent.ACTION_VIEW, news.source());
            article.addCategory(Intent.CATEGORY_BROWSABLE);
            views.setOnClickPendingIntent(R.id.btcForecast, PendingIntent.getActivity(context, 2,
                    article, PendingIntent.FLAG_IMMUTABLE));
        }

        String marketLine = marketDate.isEmpty() ? "Market —" :
                "Data " + DATA_TIME.format(Instant.parse(marketDate));
        String ihsgLine = ihsgDate.isEmpty() ? "IHSG —" : "IHSG " + ihsgDate;
        views.setTextViewText(R.id.widgetStatus, marketLine + " · " + ihsgLine);
        views.setTextViewText(R.id.widgetLastCheck,
                "Checked " + DATA_TIME.format(Instant.now()) + " · Market " + marketStatus
                        + " · IHSG " + ihsgStatus + " · BTC " + btcStatus
                        + " · Est " + forecastStatus);
        return views;
    }

    private static <T> T awaitResult(Future<T> request, long deadline) {
        try {
            if (request.isDone()) return request.get();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new java.util.concurrent.TimeoutException();
            return request.get(remaining, TimeUnit.NANOSECONDS);
        } catch (Exception ignored) {
            request.cancel(true);
            return null;
        }
    }

    private static BtcNews fetchBtcNews() throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(NEWS_FEED).openConnection();
        try {
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(4000);
            conn.setRequestProperty("Accept", "application/rss+xml, application/xml");
            conn.setRequestProperty("User-Agent", "HANZ-Trade-Android");
            if (conn.getResponseCode() != 200) return null;

            try (var stream = conn.getInputStream()) {
                XmlPullParser parser = android.util.Xml.newPullParser();
                parser.setInput(stream, null);
                return readBtcNews(parser, Instant.now());
            }
        } finally {
            conn.disconnect();
        }
    }

    private static BtcNews readBtcNews(XmlPullParser parser, Instant now) throws Exception {
        Instant newestItem = Instant.MIN;
        Instant newestCatalyst = Instant.MIN;
        String topic = "";
        Uri source = null;
        String link = "";
        String title = "";
        String published = "";
        int itemDepth = -1;
        for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            String tag = parser.getName();
            if (event == XmlPullParser.START_TAG) {
                if ("item".equals(tag)) {
                    itemDepth = parser.getDepth();
                    title = "";
                    published = "";
                    link = "";
                } else if (itemDepth >= 0 && parser.getDepth() == itemDepth + 1) {
                    if ("title".equals(tag)) title = parser.nextText();
                    if ("link".equals(tag)) link = parser.nextText();
                    if ("pubDate".equals(tag)) published = parser.nextText();
                }
            } else if (event == XmlPullParser.END_TAG && "item".equals(tag)
                    && parser.getDepth() == itemDepth) {
                itemDepth = -1;
                Instant time;
                try {
                    time = ZonedDateTime.parse(published, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                } catch (DateTimeParseException invalidDate) {
                    continue;
                }
                if (time.isAfter(now) || time.isBefore(now.minusSeconds(NEWS_MAX_AGE_SECONDS))) continue;
                if (time.isAfter(newestItem)) newestItem = time;
                String normalized = title.toLowerCase(Locale.ROOT);
                if (time.isAfter(newestCatalyst) && BTC_TOPIC.matcher(normalized).find()
                        && NEWS_CATALYST.matcher(normalized).find()) {
                    Uri article = Uri.parse(link.trim());
                    if (!"https".equalsIgnoreCase(article.getScheme())
                            || !("www.coindesk.com".equalsIgnoreCase(article.getHost())
                            || "coindesk.com".equalsIgnoreCase(article.getHost()))
                            || article.getUserInfo() != null) continue;
                    newestCatalyst = time;
                    source = article;
                    topic = newsTopic(normalized);
                }
            }
        }
        if (newestItem.equals(Instant.MIN)) return new BtcNews("Belum ada berita terbaru dari CoinDesk", null);
        if (source == null) return new BtcNews("Belum ada pemicu BTC terbaru dari CoinDesk", null);
        return new BtcNews("Harga bisa bergejolak · " + topic + "\n"
                + "CoinDesk " + DATA_TIME.format(newestCatalyst) + " · Ketuk untuk baca", source);
    }

    private static String newsTopic(String title) {
        if (title.contains("quantum") || title.contains("cryptograph")) return "Keamanan kriptografi";
        if (title.contains("liquidat")) return "Likuidasi posisi";
        if (title.contains("etf")) return "Perkembangan ETF";
        if (title.contains("outflow") || title.contains("inflow")) return "Arus dana";
        if (title.matches(".*\\b(fed|fomc|inflation|payrolls?|interest rates?|tariffs?)\\b.*")) {
            return "Ekonomi dan kebijakan AS";
        }
        if (title.contains("hack")) return "Insiden keamanan";
        return "Regulasi";
    }

    private static JSONObject getJson(String endpoint) throws Exception {
        String requestUrl = endpoint;
        if (endpoint.startsWith(DATA_ROOT)) {
            requestUrl += (endpoint.contains("?") ? "&" : "?")
                    + "refresh=" + System.currentTimeMillis();
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(requestUrl).openConnection();
        try {
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0");
            conn.setRequestProperty("Pragma", "no-cache");
            conn.setRequestProperty("User-Agent", "HANZ-Trade-Android/2.6");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
                return new JSONObject(body.toString());
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String btcForecast(JSONArray history, double price) throws Exception {
        int n = history.length();
        if (n < 722) throw new IllegalStateException("Insufficient hourly history");
        double[] values = new double[n];
        long[] times = new long[n];
        for (int i = 0; i < n; i++) {
            JSONArray point = history.getJSONArray(i);
            times[i] = point.getLong(0);
            values[i] = point.getDouble(1);
            if (!Double.isFinite(values[i]) || values[i] <= 0
                    || (i > 0 && times[i] <= times[i - 1])) {
                throw new IllegalStateException("Invalid BTC history");
            }
        }
        int end = n - 2;
        if (System.currentTimeMillis() - times[end] > 172800000L) {
            throw new IllegalStateException("Stale BTC history");
        }

        StringBuilder out = new StringBuilder("BTC historical estimate");
        int[] horizonsHours = {24, 168, 720};
        String[] labels = {"24h", "7d", "30d"};
        for (int h = 0; h < horizonsHours.length; h++) {
            int lag = horizonsHours[h];
            double[] returns = new double[end - lag + 1];
            for (int i = lag; i <= end; i++) {
                returns[i - lag] = Math.log(values[i] / values[i - lag]);
            }
            java.util.Arrays.sort(returns);
            int count = returns.length;
            double median = (returns[(count - 1) / 2] + returns[count / 2]) / 2;
            double estimate = price * Math.exp(median);
            if (!Double.isFinite(estimate) || estimate <= 0) {
                throw new IllegalStateException("Invalid BTC estimate");
            }
            out.append(" · ").append(labels[h]).append(": $").append(format(estimate, 0));
        }
        return out.toString();
    }

    private void setMarket(RemoteViews views, int valueId, int changeId, JSONObject item,
                           String prefix, int digits, Context context, String key) {
        double price = item.optDouble("price", Double.NaN);
        double change = item.optDouble("change_pct", 0.0);
        boolean available = !Double.isNaN(price) && price > 0;
        String value = available ? prefix + format(price, digits) : "Unavailable";
        String changeText = available ? changeLabel(change) : "—";
        views.setTextViewText(valueId, value);
        views.setTextViewText(changeId, changeText);
        views.setTextColor(changeId, change > 0 ? GREEN : change < 0 ? RED : NEUTRAL);

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(key + "_value", value)
                .putString(key + "_change", changeText)
                .putInt(key + "_color", change > 0 ? GREEN : change < 0 ? RED : NEUTRAL)
                .apply();
    }

    private void applyCached(Context context, RemoteViews views) {
        var p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        applyOne(views, p, R.id.usdIdrValue, R.id.usdIdrChange, "usd");
        applyOne(views, p, R.id.aedIdrValue, R.id.aedIdrChange, "aed");
        applyOne(views, p, R.id.uaeGoldValue, R.id.uaeGoldChange, "uae_gold");
        applyOne(views, p, R.id.antamValue, R.id.antamChange, "antam");
        applyOne(views, p, R.id.ihsgValue, R.id.ihsgChange, "ihsg");
        applyOne(views, p, R.id.btcUsdValue, R.id.btcUsdChange, "btc");
        views.setTextViewText(R.id.beiCandidates, p.getString("candidates", "No candidates"));
    }

    private void applyOne(RemoteViews views, android.content.SharedPreferences p,
                          int valueId, int changeId, String key) {
        views.setTextViewText(valueId, p.getString(key + "_value", "—"));
        views.setTextViewText(changeId, p.getString(key + "_change", "—"));
        views.setTextColor(changeId, p.getInt(key + "_color", NEUTRAL));
    }

    private RemoteViews baseViews(Context context) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.currency_widget);
        Intent open = new Intent(context, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.widgetRoot, openPi);
        views.setOnClickPendingIntent(R.id.btcForecast, null);

        Intent refresh = new Intent(context, CurrencyWidgetProvider.class);
        refresh.setAction(ACTION_REFRESH);
        PendingIntent refreshPi = PendingIntent.getBroadcast(context, 1, refresh,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.refreshButton, refreshPi);
        return views;
    }

    private static String candidateText(JSONArray candidates) {
        if (candidates == null || candidates.length() == 0) return "0 candidates";
        StringBuilder tickers = new StringBuilder();
        int limit = Math.min(candidates.length(), 4);
        for (int i = 0; i < limit; i++) {
            String ticker;
            Object value = candidates.opt(i);
            if (value instanceof JSONObject) ticker = ((JSONObject) value).optString("ticker", "");
            else ticker = String.valueOf(value);
            ticker = ticker.replace(".JK", "").trim().toUpperCase(Locale.US);
            if (ticker.isEmpty()) continue;
            if (tickers.length() > 0) tickers.append(" · ");
            tickers.append(ticker);
        }
        return candidates.length() + " · " + (tickers.length() == 0 ? "candidates" : tickers);
    }

    private static String changeLabel(double change) {
        if (Math.abs(change) < 0.005) return "— 0.00%";
        return (change > 0 ? "▲ " : "▼ ") + format(Math.abs(change), 2) + "%";
    }

    private static String format(double value, int digits) {
        StringBuilder pattern = new StringBuilder("#,##0");
        if (digits > 0) {
            pattern.append(".");
            for (int i = 0; i < digits; i++) pattern.append("0");
        }
        return new DecimalFormat(pattern.toString()).format(value);
    }
}
