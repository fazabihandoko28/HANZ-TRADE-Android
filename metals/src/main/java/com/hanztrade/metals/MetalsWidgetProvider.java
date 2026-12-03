package com.hanztrade.metals;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService FETCHERS = Executors.newFixedThreadPool(2);
    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("HH:mm", Locale.US).withZone(ZoneId.systemDefault());
    private static final DecimalFormat PRICE = new DecimalFormat("#,##0.00");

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
        var cache = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        double gold = cache.getFloat("gold_aed_g", 0f);
        double silver = cache.getFloat("silver_aed_g", 0f);
        long updated = cache.getLong("updated_ms", 0L);
        setPrices(views, gold, silver);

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
        } catch (Exception ignored) {
            goldFuture.cancel(true);
        }
        try {
            Quote quote = silverFuture.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            silver = quote.aedPerGram;
            updated = Math.max(updated, quote.updatedMillis);
            silverLive = true;
            cache.edit().putFloat("silver_aed_g", (float) silver).putLong("updated_ms", updated).apply();
        } catch (Exception ignored) {
            silverFuture.cancel(true);
        }

        setPrices(views, gold, silver);
        String status;
        if (goldLive && silverLive) status = "Spot · AED/g · Live " + CLOCK.format(Instant.ofEpochMilli(updated));
        else if (gold > 0 || silver > 0) status = "Spot · AED/g · Saved " + CLOCK.format(Instant.ofEpochMilli(updated));
        else status = "Spot · AED/g · Waiting for connection";
        views.setTextViewText(R.id.metalsStatus, status);
        manager.updateAppWidget(id, views);
    }

    private static void setPrices(RemoteViews views, double gold, double silver) {
        views.setTextViewText(R.id.goldPrice, gold > 0 ? "AED " + PRICE.format(gold) : "—");
        views.setTextViewText(R.id.silverPrice, silver > 0 ? "AED " + PRICE.format(silver) : "—");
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
            connection.setRequestProperty("User-Agent", "HANZ-Gold-Silver/1.0");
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

    private static final class Quote {
        final double aedPerGram;
        final long updatedMillis;

        Quote(double aedPerGram, long updatedMillis) {
            this.aedPerGram = aedPerGram;
            this.updatedMillis = updatedMillis;
        }
    }
}
