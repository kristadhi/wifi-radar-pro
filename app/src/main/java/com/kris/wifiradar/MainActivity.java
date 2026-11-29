package com.kris.wifiradar;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private WebView webView;
    private WifiManager wifiManager;
    private Handler scanHandler;
    private boolean isScanning = true;
    private static final int PERMISSION_REQUEST_CODE = 101;
    private static final int SCAN_INTERVAL_MS = 1800;

    private final BroadcastReceiver wifiScanReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pushScanResultsToWeb();
        }
    };

    private final Runnable autoScanRunnable = new Runnable() {
        @Override
        public void run() {
            if (isScanning && hasPermissions()) {
                triggerWifiScan();
            }
            scanHandler.postDelayed(this, SCAN_INTERVAL_MS);
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        scanHandler = new Handler(Looper.getMainLooper());

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                checkAndRequestPermissions();
            }
        });

        webView.addJavascriptInterface(new WifiBridge(), "AndroidWifi");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    private boolean hasPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void checkAndRequestPermissions() {
        if (!hasPermissions() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            List<String> perms = new ArrayList<>();
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            if (Build.VERSION.SDK_INT >= 33) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            }
            if (Build.VERSION.SDK_INT <= 28) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
            requestPermissions(perms.toArray(new String[0]), PERMISSION_REQUEST_CODE);
        } else {
            checkLocationServiceEnabled();
            triggerWifiScan();
        }
    }

    private void checkLocationServiceEnabled() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean gpsEnabled = false;
        boolean networkEnabled = false;
        try {
            gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            networkEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception ignored) {}

        if (!gpsEnabled && !networkEnabled) {
            Toast.makeText(this, "Aktifkan GPS/Lokasi agar Android mengizinkan pembacaan Wi-Fi!", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                checkLocationServiceEnabled();
                triggerWifiScan();
            } else {
                Toast.makeText(this, "Izin Lokasi ditolak. Chip Wi-Fi tidak bisa dibaca.", Toast.LENGTH_LONG).show();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void triggerWifiScan() {
        if (wifiManager == null) return;
        if (!wifiManager.isWifiEnabled()) {
            try {
                wifiManager.setWifiEnabled(true);
            } catch (Exception ignored) {}
        }
        wifiManager.startScan();
        pushScanResultsToWeb();
    }

    @SuppressLint("MissingPermission")
    private void pushScanResultsToWeb() {
        if (!hasPermissions() || wifiManager == null) return;

        List<ScanResult> results = wifiManager.getScanResults();
        if (results == null) results = new ArrayList<>();

        Collections.sort(results, new Comparator<ScanResult>() {
            @Override
            public int compare(ScanResult a, ScanResult b) {
                return Integer.compare(b.level, a.level);
            }
        });

        WifiInfo connInfo = wifiManager.getConnectionInfo();
        String connectedBssid = (connInfo != null && connInfo.getBSSID() != null) ? connInfo.getBSSID().toUpperCase(Locale.US) : "";
        int linkSpeed = (connInfo != null) ? connInfo.getLinkSpeed() : -1;
        int ipAddr = (connInfo != null) ? connInfo.getIpAddress() : 0;
        String ipStr = (ipAddr != 0) ? String.format(Locale.US, "%d.%d.%d.%d",
                (ipAddr & 0xff), (ipAddr >> 8 & 0xff), (ipAddr >> 16 & 0xff), (ipAddr >> 24 & 0xff)) : "-";

        StringBuilder json = new StringBuilder();
        json.append("{");
        json.append("\"androidVer\":").append(Build.VERSION.SDK_INT).append(",");
        json.append("\"wifiEnabled\":").append(wifiManager.isWifiEnabled()).append(",");
        json.append("\"connectedBssid\":\"").append(escapeJson(connectedBssid)).append("\",");
        json.append("\"txSpeedMbps\":").append(linkSpeed).append(",");
        json.append("\"localIp\":\"").append(ipStr).append("\",");
        json.append("\"networks\":[");

        for (int i = 0; i < results.size(); i++) {
            ScanResult sr = results.get(i);
            if (i > 0) json.append(",");
            int widthCode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) ? sr.channelWidth : 0;
            json.append("{");
            json.append("\"ssid\":\"").append(escapeJson(sr.SSID)).append("\",");
            json.append("\"bssid\":\"").append(escapeJson(sr.BSSID != null ? sr.BSSID.toUpperCase(Locale.US) : "")).append("\",");
            json.append("\"rssi\":").append(sr.level).append(",");
            json.append("\"freq\":").append(sr.frequency).append(",");
            json.append("\"width\":").append(widthCode).append(",");
            json.append("\"sec\":\"").append(escapeJson(sr.capabilities)).append("\"");
            json.append("}");
        }
        json.append("]}");

        final String payload = json.toString();
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) {
                    webView.evaluateJavascript("window.onWifiData(" + payload + ");", null);
                }
            }
        });
    }

    private String escapeJson(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(wifiScanReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(wifiScanReceiver, filter);
        }
        scanHandler.post(autoScanRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(wifiScanReceiver);
        } catch (Exception ignored) {}
        scanHandler.removeCallbacks(autoScanRunnable);
    }

    public class WifiBridge {
        @JavascriptInterface
        public void forceScan() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    triggerWifiScan();
                }
            });
        }

        @JavascriptInterface
        public void setAutoScan(boolean active) {
            isScanning = active;
        }

        @JavascriptInterface
        public void saveCsv(final String csvContent) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String fileName = "wifi_mapping_" + System.currentTimeMillis() + ".csv";
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                            values.put(MediaStore.Downloads.MIME_TYPE, "text/csv");
                            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                            if (uri != null) {
                                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                                    if (out != null) {
                                        out.write(csvContent.getBytes(StandardCharsets.UTF_8));
                                    }
                                }
                                Toast.makeText(MainActivity.this, "Tersimpan di folder Download: " + fileName, Toast.LENGTH_LONG).show();
                            }
                        } else {
                            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                            if (!dir.exists()) dir.mkdirs();
                            File file = new File(dir, fileName);
                            try (FileOutputStream fos = new FileOutputStream(file)) {
                                fos.write(csvContent.getBytes(StandardCharsets.UTF_8));
                            }
                            Toast.makeText(MainActivity.this, "Tersimpan: " + file.getAbsolutePath(), Toast.LENGTH_LONG).show();
                        }
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Gagal menyimpan CSV: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
    }
}
