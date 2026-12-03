package com.hanztrade.metals;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class MetalsWidgetProvider extends AppWidgetProvider {
    private static final String ACTION_REFRESH = "com.hanztrade.metals.REFRESH";
    private static final String PREFS = "metals_widget_cache";
    private static final double TROY_OUNCE_GRAMS = 31.1034768;
    private static final double USD_AED_PEG = 3.6725;
    private static final long SAMPLE_EVERY_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long HISTORY_WINDOW_MS = TimeUnit.HOURS.toMillis(24);
    private static final int MAX_SAMPLES = 72;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService FETCHERS = Executors.newFixedThreadPool(2);
    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HH:mm", Locale.US).withZone(ZoneId.systemDefault());
    private static final DecimalFormat PRICE = new DecimalFormat("#,##0.00");
    private static final DecimalFormat PERCENT = new DecimalFormat("0.00");

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        if (ids == null || ids.length == 0) return;
        PendingResult pending = goAsync();
        WORKER.execute(() -> {
            try {
                for (int id : ids) updateWidget(context, manager, id);
            } finally {
                pending.finish();
            }
        });
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (ACTION_REFRESH.equals(intent.getAction())) {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            int[] ids = manager.getAppWidgetIds(new ComponentName(context, MetalsWidgetProvider.class));
            onUpdate(context, manager, ids);
        }
    }

    private static void updateWidget(Context context, AppWidgetManager manager, int id) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.metals_widget);
        SharedPreferences cache = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        double gold = cache.getFloat("gold_aed_g", 0f);
        double silver = cache.getFloat("silver_aed_g", 0f);
        long updated = cache.getLong("updated_ms", 0L);
        setPrices(views, gold, silver);
        renderTrend(context, views, cache, "gold", gold, false);
        renderTrend(context, views, cache, "silver", silver, false);

        Intent refresh = new Intent(context, MetalsWidgetProvider.class).setAction(ACTION_REFRESH);
        PendingIntent refreshIntent = PendingIntent.getBroadcast(
                context, id, refresh, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        views.setOnClickPendingIntent(R.id.metalsRefresh, refreshIntent);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
        Future<Quote> goldFuture = FETCHERS.submit(() -> fetchQuote("XAU", 1000, 10000));
        Future<Quote> silverFuture = FETCHERS.submit(() -> fetchQuote("XAG", 5, 300));

        boolean goldLive = false;
        boolean silverLive = false;
        try {
            Quote quote = goldFuture.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            gold = quote.aedPerGram;
            updated = Math.max(updated, quote.updatedMillis);
            goldLive = true;
            cache.edit().putFloat("gold_aed_g", (float) gold).putLong("updated_ms", updated).apply();
            renderTrend(context, views, cache, "gold", gold, true);
        } catch (Exception ignored) {
            goldFuture.cancel(true);
            renderTrend(context, views, cache, "gold", gold, false);
        }
        try {
            Quote quote = silverFuture.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            silver = quote.aedPerGram;
            updated = Math.max(updated, quote.updatedMillis);
            silverLive = true;
            cache.edit().putFloat("silver_aed_g", (float) silver).putLong("updated_ms", updated).apply();
            renderTrend(context, views, cache, "silver", silver, true);
        } catch (Exception ignored) {
            silverFuture.cancel(true);
            renderTrend(context, views, cache, "silver", silver, false);
        }

        setPrices(views, gold, silver);
        String status;
        if (goldLive && silverLive) status = "Spot · AED/g · Live " + CLOCK.format(Instant.ofEpochMilli(updated));
        else if (gold > 0 || silver > 0) status = "Spot · AED/g · Saved " + (updated > 0 ? CLOCK.format(Instant.ofEpochMilli(updated)) : "—");
        else status = "Spot · AED/g · Waiting for connection";
        views.setTextViewText(R.id.metalsStatus, status);
        manager.updateAppWidget(id, views);
    }

    private static void setPrices(RemoteViews views, double gold, double silver) {
        views.setTextViewText(R.id.goldPrice, gold > 0 ? "AED " + PRICE.format(gold) : "—");
        views.setTextViewText(R.id.silverPrice, silver > 0 ? "AED " + PRICE.format(silver) : "—");
    }

    private static void renderTrend(Context context, RemoteViews views, SharedPreferences cache,
                                    String key, double currentPrice, boolean record) {
        List<Sample> samples = readSamples(cache.getString(key + "_trend", "[]"));
        Trend trend = record && currentPrice > 0
                ? recordSample(cache, key, samples, currentPrice)
                : latestTrend(samples);
        int color = trend.hasValue
                ? (trend.changePct > 0.005 ? Color.rgb(45, 196, 125)
                : (trend.changePct < -0.005 ? Color.rgb(255, 92, 106) : Color.rgb(145, 160, 182)))
                : Color.rgb(145, 160, 182);
        String text;
        if (!trend.hasValue) text = "Trend collecting";
        else if (Math.abs(trend.changePct) <= 0.005) text = "— 0.00% since check";
        else text = (trend.changePct > 0 ? "▲ +" : "▼ ") + PERCENT.format(Math.abs(trend.changePct))
                    + "% since check";
        int textId = key.equals("gold") ? R.id.goldTrend : R.id.silverTrend;
        int imageId = key.equals("gold") ? R.id.goldSparkline : R.id.silverSparkline;
        views.setTextViewText(textId, text);
        views.setTextColor(textId, color);
        views.setImageViewBitmap(imageId, drawSparkline(context, samples, color));
    }

    private static Trend recordSample(SharedPreferences cache, String key,
                                      List<Sample> samples, double currentPrice) {
        long now = System.currentTimeMillis();
        double previous = samples.isEmpty() ? 0 : samples.get(samples.size() - 1).price;
        long lastTime = samples.isEmpty() ? 0 : samples.get(samples.size() - 1).time;

        if (lastTime == 0 || now - lastTime >= SAMPLE_EVERY_MS) {
            samples.add(new Sample(now, currentPrice));
        }
        long cutoff = now - HISTORY_WINDOW_MS;
        samples.removeIf(sample -> sample.time < cutoff);
        while (samples.size() > MAX_SAMPLES) samples.remove(0);

        try {
            JSONArray array = new JSONArray();
            for (Sample sample : samples) {
                JSONArray pair = new JSONArray();
                pair.put(sample.time);
                pair.put(sample.price);
                array.put(pair);
            }
            cache.edit().putString(key + "_trend", array.toString()).apply();
        } catch (org.json.JSONException ignored) {
            // Keep the displayed quote even if local history cannot be serialized.
        }

        if (previous <= 0) return new Trend(0, false);
        return new Trend((currentPrice - previous) / previous * 100.0, true);
    }

    private static Trend latestTrend(List<Sample> samples) {
        if (samples.size() < 2) return new Trend(0, false);
        Sample previous = samples.get(samples.size() - 2);
        Sample latest = samples.get(samples.size() - 1);
        if (previous.price <= 0) return new Trend(0, false);
        return new Trend((latest.price - previous.price) / previous.price * 100.0, true);
    }

    private static List<Sample> readSamples(String encoded) {
        List<Sample> samples = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(encoded);
            long cutoff = System.currentTimeMillis() - HISTORY_WINDOW_MS;
            for (int i = 0; i < array.length(); i++) {
                JSONArray pair = array.getJSONArray(i);
                long time = pair.getLong(0);
                double price = pair.getDouble(1);
                if (time >= cutoff && Double.isFinite(price) && price > 0) {
                    samples.add(new Sample(time, price));
                }
            }
        } catch (Exception ignored) {
            samples.clear();
        }
        return samples;
    }

    private static Bitmap drawSparkline(Context context, List<Sample> samples, int color) {
        float density = context.getResources().getDisplayMetrics().density;
        int width = Math.max(1, Math.round(92 * density));
        int height = Math.max(1, Math.round(22 * density));
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        if (samples.isEmpty()) return bitmap;

        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (Sample sample : samples) {
            min = Math.min(min, sample.price);
            max = Math.max(max, sample.price);
        }
        double range = max - min;
        if (range < 0.000001) range = Math.max(0.01, max * 0.0001);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1.5f, 2f * density));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);

        float pad = 2f * density;
        float usableWidth = width - 2 * pad;
        float usableHeight = height - 2 * pad;
        for (int i = 1; i < samples.size(); i++) {
            float x1 = pad + usableWidth * (i - 1) / Math.max(1, samples.size() - 1);
            float x2 = pad + usableWidth * i / Math.max(1, samples.size() - 1);
            float y1 = pad + usableHeight * (float) ((max - samples.get(i - 1).price) / range);
            float y2 = pad + usableHeight * (float) ((max - samples.get(i).price) / range);
            canvas.drawLine(x1, y1, x2, y2, paint);
        }
        return bitmap;
    }

    private static Quote fetchQuote(String symbol, double minUsdOz, double maxUsdOz) throws Exception {
        String endpoint = "https://api.gold-api.com/price/" + symbol;
        HttpURLConnection connection = (HttpURLConnection) new URL(endpoint).openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Cache-Control", "no-cache");
            connection.setRequestProperty("User-Agent", "HANZ-Gold-Silver/1.1");
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalStateException("HTTP " + status);
            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
            }
            JSONObject data = new JSONObject(body.toString());
            if (!symbol.equals(data.optString("symbol")) || !"USD".equals(data.optString("currency"))) {
                throw new IllegalStateException("Unexpected quote currency/symbol");
            }
            double usdPerTroyOunce = data.optDouble("price", Double.NaN);
            if (!Double.isFinite(usdPerTroyOunce)
                    || usdPerTroyOunce < minUsdOz || usdPerTroyOunce > maxUsdOz) {
                throw new IllegalStateException("Implausible metal quote");
            }
            long quoteTime = System.currentTimeMillis();
            String updatedAt = data.optString("updatedAt", "");
            if (!updatedAt.isEmpty()) {
                quoteTime = Instant.parse(updatedAt).toEpochMilli();
                if (Math.abs(System.currentTimeMillis() - quoteTime) > TimeUnit.HOURS.toMillis(2)) {
                    throw new IllegalStateException("Metal quote is older than 2 hours");
                }
            }
            double aedPerGram = usdPerTroyOunce / TROY_OUNCE_GRAMS * USD_AED_PEG;
            if (!Double.isFinite(aedPerGram) || aedPerGram <= 0) {
                throw new IllegalStateException("Invalid AED conversion");
            }
            return new Quote(aedPerGram, quoteTime);
        } finally {
            connection.disconnect();
        }
    }

    private static final class Sample {
        final long time;
        final double price;
        Sample(long time, double price) { this.time = time; this.price = price; }
    }

    private static final class Trend {
        final double changePct;
        final boolean hasValue;
        Trend(double changePct, boolean hasValue) {
            this.changePct = changePct;
            this.hasValue = hasValue;
        }
    }

    private static final class Quote {
        final double aedPerGram;
        final long updatedMillis;
        Quote(double aedPerGram, long updatedMillis) {
            this.aedPerGram = aedPerGram;
            this.updatedMillis = updatedMillis;
        }
    }
}
