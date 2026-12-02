package com.kris.wifiradar;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.NetworkInfo;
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
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellSignalStrengthGsm;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.CellSignalStrengthWcdma;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

public class MainActivity extends Activity implements SensorEventListener {

    private WebView webView;
    private WifiManager wifiManager;
    private LocationManager locationManager;
    private SensorManager sensorManager;
    private TelephonyManager telephonyManager;
    private ConnectivityManager connectivityManager;
    private SharedPreferences prefs;

    private Handler mainHandler;
    private boolean isScanning = true;
    private static final int PERMISSION_REQUEST_CODE = 103;
    private static final int SCAN_INTERVAL_MS = 1500;

    private float[] accelVals = new float[3];
    private float[] gravityFilter = new float[]{0f, 0f, 9.81f};
    private float[] magnetVals = new float[3];
    private boolean hasAccel = false;
    private boolean hasMagnet = false;
    private boolean hasRotVec = false;
    private boolean hasLinearAccel = false;
    private boolean hasHwStepCounter = false;

    private float rollDeg = 0f;
    private float pitchDeg = 0f;
    private float azimuthDeg = 0f;
    private float linearAccelMs2 = 0f;
    private float totalGForce = 1.0f;
    private float baroPressureHpa = -1f;
    private float baroAltMeters = Float.NaN;
    private long lastSensorPushMs = 0L;
    private String activeSensorsStr = "";

    private long lastHwStepTotal = -1L;
    private long sessionSteps = 0L;
    private long lastAccelStepTimeMs = 0L;
    private double prevAccelMag = 9.81;
    private boolean accelPeakArmed = false;

    private Location lastGpsLocation = null;
    private Location lastNetLocation = null;
    private String latestGnssJson = "{\"total\":0,\"inFix\":0,\"sats\":[]}";
    private List<CellInfo> freshCellList = null;

    private final Executor mainExecutor = new Executor() {
        @Override
        public void execute(Runnable command) {
            mainHandler.post(command);
        }
    };

    private final BroadcastReceiver wifiScanReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pushAllTelemetryToWeb();
        }
    };

    private final Runnable periodicRunnable = new Runnable() {
        @Override
        public void run() {
            if (isScanning && hasLocationPermission()) {
                triggerWifiScan();
            }
            requestFreshCellInfo();
            pushAllTelemetryToWeb();
            mainHandler.postDelayed(this, SCAN_INTERVAL_MS);
        }
    };

    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            if (status == null) return;
            int count = status.getSatelliteCount();
            int inFix = 0;
            StringBuilder sb = new StringBuilder();
            sb.append("{\"total\":").append(count).append(",\"sats\":[");
            for (int i = 0; i < count; i++) {
                boolean used = status.usedInFix(i);
                if (used) inFix++;
                if (i > 0) sb.append(",");
                int cType = status.getConstellationType(i);
                int svid = status.getSvid(i);
                float cn0 = status.getCn0DbHz(i);
                float elev = status.getElevationDegrees(i);
                float azim = status.getAzimuthDegrees(i);
                boolean eph = status.hasEphemerisData(i);
                boolean alm = status.hasAlmanacData(i);
                float freqMhz = 0f;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && status.hasCarrierFrequencyHz(i)) {
                    freqMhz = status.getCarrierFrequencyHz(i) / 1_000_000f;
                }
                sb.append("{");
                sb.append("\"type\":").append(cType).append(",");
                sb.append("\"svid\":").append(svid).append(",");
                sb.append("\"cn0\":").append(String.format(Locale.US, "%.1f", cn0)).append(",");
                sb.append("\"elev\":").append(String.format(Locale.US, "%.1f", elev)).append(",");
                sb.append("\"azim\":").append(String.format(Locale.US, "%.1f", azim)).append(",");
                sb.append("\"used\":").append(used).append(",");
                sb.append("\"eph\":").append(eph).append(",");
                sb.append("\"alm\":").append(alm).append(",");
                sb.append("\"freqMhz\":").append(String.format(Locale.US, "%.2f", freqMhz));
                sb.append("}");
            }
            sb.append("],\"inFix\":").append(inFix).append("}");
            latestGnssJson = sb.toString();
        }
    };

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location == null) return;
            if (LocationManager.GPS_PROVIDER.equals(location.getProvider())) {
                lastGpsLocation = location;
            } else {
                lastNetLocation = location;
            }
        }
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("wifi_radar_vault_v1", Context.MODE_PRIVATE);
        wifiManager = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        telephonyManager = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        mainHandler = new Handler(Looper.getMainLooper());

        detectAvailableSensors();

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

        webView.addJavascriptInterface(new AppBridge(), "AndroidBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        showExitChoiceDialog();
    }

    private void showExitChoiceDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Keluar dari Wi-Fi Radar Pro")
                .setMessage("Pilih mode keluar aplikasi:")
                .setPositiveButton("Keluar Keseluruhan", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        exitAppCompletely();
                    }
                })
                .setNeutralButton("Minimize (Latar Belakang)", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        moveTaskToBack(true);
                    }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void exitAppCompletely() {
        try {
            isScanning = false;
            mainHandler.removeCallbacks(periodicRunnable);
            if (sensorManager != null) sensorManager.unregisterListener(this);
            if (locationManager != null) {
                locationManager.unregisterGnssStatusCallback(gnssCallback);
                locationManager.removeUpdates(locationListener);
            }
        } catch (Exception ignored) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask();
        } else {
            finish();
        }
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private void detectAvailableSensors() {
        if (sensorManager == null) return;
        List<String> names = new ArrayList<>();
        if (sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null) {
            hasHwStepCounter = true;
            names.add("StepCounter");
        }
        if (sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null) {
            hasLinearAccel = true;
            names.add("LinearAccel");
        }
        if (sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null) names.add("RotationVector");
        if (sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null) names.add("Gyroscope");
        if (sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null) names.add("Accelerometer");
        if (sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null) names.add("Magnetometer");
        if (sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) != null) names.add("Barometer");
        activeSensorsStr = TextUtils.join(", ", names);
    }

    private boolean hasLocationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void checkAndRequestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            List<String> perms = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
                perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            }
            if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.READ_PHONE_STATE);
            }
            if (Build.VERSION.SDK_INT >= 29 && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.ACTIVITY_RECOGNITION);
            }
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            }
            if (Build.VERSION.SDK_INT <= 28 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
            if (!perms.isEmpty()) {
                requestPermissions(perms.toArray(new String[0]), PERMISSION_REQUEST_CODE);
                return;
            }
        }
        startLocationAndGnss();
        triggerWifiScan();
        requestFreshCellInfo();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (hasLocationPermission()) {
                startLocationAndGnss();
                triggerWifiScan();
                requestFreshCellInfo();
            } else {
                Toast.makeText(this, "Izin Lokasi diperlukan untuk Wi-Fi, GNSS, BTS, dan Pedometer.", Toast.LENGTH_LONG).show();
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void startLocationAndGnss() {
        if (!hasLocationPermission() || locationManager == null) return;
        boolean gpsOn = false;
        boolean netOn = false;
        try {
            gpsOn = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
            netOn = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception ignored) {}

        if (!gpsOn && !netOn) {
            Toast.makeText(this, "Aktifkan GPS/Lokasi pada HP untuk pembacaan lengkap!", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        }

        try {
            locationManager.registerGnssStatusCallback(gnssCallback, mainHandler);
        } catch (Exception ignored) {}

        try {
            if (gpsOn) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0f, locationListener, Looper.getMainLooper());
                Location last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (last != null) lastGpsLocation = last;
            }
            if (netOn) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2500, 0f, locationListener, Looper.getMainLooper());
                Location lastN = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (lastN != null) lastNetLocation = lastN;
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void triggerWifiScan() {
        if (wifiManager == null) return;
        if (!wifiManager.isWifiEnabled()) {
            try { wifiManager.setWifiEnabled(true); } catch (Exception ignored) {}
        }
        wifiManager.startScan();
    }

    @SuppressLint("MissingPermission")
    private void requestFreshCellInfo() {
        if (!hasLocationPermission() || telephonyManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                telephonyManager.requestCellInfoUpdate(mainExecutor, new TelephonyManager.CellInfoCallback() {
                    @Override
                    public void onCellInfo(List<CellInfo> cellInfo) {
                        if (cellInfo != null && !cellInfo.isEmpty()) {
                            freshCellList = cellInfo;
                        }
                    }
                });
            } catch (Exception ignored) {}
        }
    }

    private String formatIntIp(int ipAddr) {
        if (ipAddr == 0) return "-";
        return String.format(Locale.US, "%d.%d.%d.%d",
                (ipAddr & 0xff), (ipAddr >> 8 & 0xff), (ipAddr >> 16 & 0xff), (ipAddr >> 24 & 0xff));
    }

    @SuppressWarnings("deprecation")
    private String getNetworkModeInfo() {
        try {
            if (connectivityManager != null) {
                NetworkInfo ni = connectivityManager.getActiveNetworkInfo();
                if (ni != null && ni.isConnected()) {
                    String typeName = ni.getTypeName();
                    return "{\"online\":true,\"netType\":\"" + escapeJson(typeName) + "\"}";
                }
            }
        } catch (Exception ignored) {}
        return "{\"online\":false,\"netType\":\"OFFLINE\"}";
    }

    private synchronized void recordStepsIncrement(int delta) {
        if (delta <= 0) return;
        sessionSteps += delta;
        try {
            Date now = new Date();
            String hourKey = new SimpleDateFormat("yyyy-MM-dd HH:00", Locale.US).format(now);
            String dayKey = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now);
            String monthKey = new SimpleDateFormat("yyyy-MM", Locale.US).format(now);
            String yearKey = new SimpleDateFormat("yyyy", Locale.US).format(now);

            String raw = prefs.getString("pedo_history_v1", "{\"hours\":{},\"days\":{},\"months\":{},\"years\":{},\"totalAllTime\":0}");
            JSONObject root = new JSONObject(raw);

            JSONObject hours = root.optJSONObject("hours");
            if (hours == null) { hours = new JSONObject(); root.put("hours", hours); }
            hours.put(hourKey, hours.optLong(hourKey, 0L) + delta);

            JSONObject days = root.optJSONObject("days");
            if (days == null) { days = new JSONObject(); root.put("days", days); }
            days.put(dayKey, days.optLong(dayKey, 0L) + delta);

            JSONObject months = root.optJSONObject("months");
            if (months == null) { months = new JSONObject(); root.put("months", months); }
            months.put(monthKey, months.optLong(monthKey, 0L) + delta);

            JSONObject years = root.optJSONObject("years");
            if (years == null) { years = new JSONObject(); root.put("years", years); }
            years.put(yearKey, years.optLong(yearKey, 0L) + delta);

            root.put("totalAllTime", root.optLong("totalAllTime", 0L) + delta);
            prefs.edit().putString("pedo_history_v1", root.toString()).apply();
        } catch (Exception ignored) {}
    }

    @SuppressLint("MissingPermission")
    private void pushAllTelemetryToWeb() {
        if (webView == null) return;

        StringBuilder wifiJson = new StringBuilder();
        wifiJson.append("{");
        if (hasLocationPermission() && wifiManager != null) {
            List<ScanResult> results = wifiManager.getScanResults();
            if (results == null) results = new ArrayList<>();
            Collections.sort(results, new Comparator<ScanResult>() {
                @Override
                public int compare(ScanResult a, ScanResult b) {
                    return Integer.compare(b.level, a.level);
                }
            });

            WifiInfo conn = wifiManager.getConnectionInfo();
            String connBssid = (conn != null && conn.getBSSID() != null) ? conn.getBSSID().toUpperCase(Locale.US) : "";
            String connSsid = (conn != null && conn.getSSID() != null) ? conn.getSSID().replace("\"", "") : "";
            if ("<unknown ssid>".equalsIgnoreCase(connSsid)) connSsid = "";
            int linkSpeed = (conn != null) ? conn.getLinkSpeed() : -1;
            String ipStr = (conn != null) ? formatIntIp(conn.getIpAddress()) : "-";

            String gwStr = "-";
            try {
                DhcpInfo dhcp = wifiManager.getDhcpInfo();
                if (dhcp != null && dhcp.gateway != 0) gwStr = formatIntIp(dhcp.gateway);
            } catch (Exception ignored) {}

            wifiJson.append("\"connectedBssid\":\"").append(escapeJson(connBssid)).append("\",");
            wifiJson.append("\"connectedSsid\":\"").append(escapeJson(connSsid)).append("\",");
            wifiJson.append("\"txSpeedMbps\":").append(linkSpeed).append(",");
            wifiJson.append("\"localIp\":\"").append(ipStr).append("\",");
            wifiJson.append("\"gatewayIp\":\"").append(gwStr).append("\",");
            wifiJson.append("\"networks\":[");
            for (int i = 0; i < results.size(); i++) {
                ScanResult sr = results.get(i);
                if (i > 0) wifiJson.append(",");
                int widthCode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) ? sr.channelWidth : 0;
                wifiJson.append("{");
                wifiJson.append("\"ssid\":\"").append(escapeJson(sr.SSID)).append("\",");
                wifiJson.append("\"bssid\":\"").append(escapeJson(sr.BSSID != null ? sr.BSSID.toUpperCase(Locale.US) : "")).append("\",");
                wifiJson.append("\"rssi\":").append(sr.level).append(",");
                wifiJson.append("\"freq\":").append(sr.frequency).append(",");
                wifiJson.append("\"width\":").append(widthCode).append(",");
                wifiJson.append("\"sec\":\"").append(escapeJson(sr.capabilities)).append("\"");
                wifiJson.append("}");
            }
            wifiJson.append("]");
        } else {
            wifiJson.append("\"connectedBssid\":\"\",\"connectedSsid\":\"\",\"txSpeedMbps\":-1,\"localIp\":\"-\",\"gatewayIp\":\"-\",\"networks\":[]");
        }
        wifiJson.append("}");

        StringBuilder locJson = new StringBuilder();
        locJson.append("{");
        if (lastGpsLocation != null) {
            float vAcc = -1f;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && lastGpsLocation.hasVerticalAccuracy()) {
                vAcc = lastGpsLocation.getVerticalAccuracyMeters();
            }
            locJson.append("\"hasGps\":true,");
            locJson.append("\"lat\":").append(String.format(Locale.US, "%.6f", lastGpsLocation.getLatitude())).append(",");
            locJson.append("\"lon\":").append(String.format(Locale.US, "%.6f", lastGpsLocation.getLongitude())).append(",");
            locJson.append("\"gpsAlt\":").append(String.format(Locale.US, "%.1f", lastGpsLocation.getAltitude())).append(",");
            locJson.append("\"hAcc\":").append(String.format(Locale.US, "%.1f", lastGpsLocation.getAccuracy())).append(",");
            locJson.append("\"vAcc\":").append(String.format(Locale.US, "%.1f", vAcc)).append(",");
            locJson.append("\"speedMs\":").append(String.format(Locale.US, "%.2f", lastGpsLocation.getSpeed())).append(",");
            locJson.append("\"speedKmh\":").append(String.format(Locale.US, "%.1f", lastGpsLocation.getSpeed() * 3.6f)).append(",");
            locJson.append("\"bearing\":").append(String.format(Locale.US, "%.1f", lastGpsLocation.getBearing())).append(",");
        } else {
            locJson.append("\"hasGps\":false,\"lat\":0,\"lon\":0,\"gpsAlt\":0,\"hAcc\":-1,\"vAcc\":-1,\"speedMs\":0,\"speedKmh\":0,\"bearing\":0,");
        }
        if (lastNetLocation != null) {
            locJson.append("\"hasAgps\":true,");
            locJson.append("\"agpsAlt\":").append(String.format(Locale.US, "%.1f", lastNetLocation.getAltitude())).append(",");
            locJson.append("\"agpsLat\":").append(String.format(Locale.US, "%.6f", lastNetLocation.getLatitude())).append(",");
            locJson.append("\"agpsLon\":").append(String.format(Locale.US, "%.6f", lastNetLocation.getLongitude())).append(",");
        } else {
            locJson.append("\"hasAgps\":false,\"agpsAlt\":0,\"agpsLat\":0,\"agpsLon\":0,");
        }
        locJson.append("\"baroHpa\":").append(String.format(Locale.US, "%.2f", baroPressureHpa)).append(",");
        locJson.append("\"baroAlt\":").append(Float.isNaN(baroAltMeters) ? "null" : String.format(Locale.US, "%.1f", baroAltMeters)).append(",");
        locJson.append("\"sessionSteps\":").append(sessionSteps).append(",");
        locJson.append("\"linAccel\":").append(String.format(Locale.US, "%.2f", linearAccelMs2)).append(",");
        locJson.append("\"gForce\":").append(String.format(Locale.US, "%.2f", totalGForce)).append(",");
        locJson.append("\"azimuth\":").append(String.format(Locale.US, "%.1f", azimuthDeg)).append(",");
        locJson.append("\"pitch\":").append(String.format(Locale.US, "%.1f", pitchDeg)).append(",");
        locJson.append("\"roll\":").append(String.format(Locale.US, "%.1f", rollDeg)).append(",");
        locJson.append("\"sensors\":\"").append(escapeJson(activeSensorsStr)).append("\"");
        locJson.append("}");

        String cellJson = buildCellJson();
        String netJson = getNetworkModeInfo();

        final String masterPayload = "{\"wifi\":" + wifiJson + ",\"gnss\":" + latestGnssJson + ",\"loc\":" + locJson + ",\"cell\":" + cellJson + ",\"net\":" + netJson + "}";
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) {
                    webView.evaluateJavascript("window.onTelemetryData(" + masterPayload + ");", null);
                }
            }
        });
    }

    @SuppressLint("MissingPermission")
    private String buildCellJson() {
        String operator = (telephonyManager != null && telephonyManager.getNetworkOperatorName() != null)
                ? telephonyManager.getNetworkOperatorName() : "Unknown Operator";
        StringBuilder sb = new StringBuilder();
        sb.append("{\"operator\":\"").append(escapeJson(operator)).append("\",\"cells\":[");

        if (hasLocationPermission() && telephonyManager != null) {
            List<CellInfo> cells = freshCellList;
            if (cells == null || cells.isEmpty()) {
                try { cells = telephonyManager.getAllCellInfo(); } catch (Exception ignored) {}
            }

            if (cells != null) {
                boolean first = true;
                for (CellInfo ci : cells) {
                    if (ci == null) continue;
                    String entry = parseSingleCell(ci);
                    if (entry != null) {
                        if (!first) sb.append(",");
                        sb.append(entry);
                        first = false;
                    }
                }
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    private String parseSingleCell(CellInfo ci) {
        boolean reg = ci.isRegistered();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ci instanceof CellInfoNr) {
            CellInfoNr nr = (CellInfoNr) ci;
            CellIdentityNr id = (CellIdentityNr) nr.getCellIdentity();
            CellSignalStrengthNr ss = (CellSignalStrengthNr) nr.getCellSignalStrength();
            long nci = id.getNci();
            int pci = id.getPci();
            int tac = id.getTac();
            int arfcn = id.getNrarfcn();
            int rsrp = ss.getSsRsrp();
            int rsrq = ss.getSsRsrq();
            int sinr = ss.getSsSinr();
            int dbm = ss.getDbm();
            return String.format(Locale.US,
                    "{\"gen\":\"5G NR\",\"reg\":%b,\"cid\":\"%d\",\"pci\":%d,\"tac\":%d,\"arfcn\":%d,\"rsrp\":%d,\"rsrq\":%d,\"sinr\":%d,\"cqi\":-1,\"ta\":-1,\"dbm\":%d}",
                    reg, nci, pci, tac, arfcn, rsrp, rsrq, sinr, dbm);
        } else if (ci instanceof CellInfoLte) {
            CellInfoLte lte = (CellInfoLte) ci;
            CellIdentityLte id = lte.getCellIdentity();
            CellSignalStrengthLte ss = lte.getCellSignalStrength();
            int cid = id.getCi();
            int pci = id.getPci();
            int tac = id.getTac();
            int earfcn = id.getEarfcn();
            int dbm = ss.getDbm();
            int ta = ss.getTimingAdvance();
            int rsrp = dbm;
            int rsrq = Integer.MAX_VALUE;
            int sinr = Integer.MAX_VALUE;
            int cqi = -1;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                rsrp = ss.getRsrp();
                rsrq = ss.getRsrq();
                sinr = ss.getRssnr();
                cqi = ss.getCqi();
            }
            return String.format(Locale.US,
                    "{\"gen\":\"4G LTE\",\"reg\":%b,\"cid\":\"%d\",\"pci\":%d,\"tac\":%d,\"arfcn\":%d,\"rsrp\":%d,\"rsrq\":%d,\"sinr\":%d,\"cqi\":%d,\"ta\":%d,\"dbm\":%d}",
                    reg, cid, pci, tac, earfcn, rsrp, rsrq, sinr, cqi, ta, dbm);
        } else if (ci instanceof CellInfoWcdma) {
            CellInfoWcdma w = (CellInfoWcdma) ci;
            CellIdentityWcdma id = w.getCellIdentity();
            CellSignalStrengthWcdma ss = w.getCellSignalStrength();
            int cid = id.getCid();
            int psc = id.getPsc();
            int lac = id.getLac();
            int uarfcn = id.getUarfcn();
            int dbm = ss.getDbm();
            return String.format(Locale.US,
                    "{\"gen\":\"3G WCDMA\",\"reg\":%b,\"cid\":\"%d\",\"pci\":%d,\"tac\":%d,\"arfcn\":%d,\"rsrp\":%d,\"rsrq\":2147483647,\"sinr\":2147483647,\"cqi\":-1,\"ta\":-1,\"dbm\":%d}",
                    reg, cid, psc, lac, uarfcn, dbm, dbm);
        } else if (ci instanceof CellInfoGsm) {
            CellInfoGsm g = (CellInfoGsm) ci;
            CellIdentityGsm id = g.getCellIdentity();
            CellSignalStrengthGsm ss = g.getCellSignalStrength();
            int cid = id.getCid();
            int lac = id.getLac();
            int arfcn = id.getArfcn();
            int dbm = ss.getDbm();
            return String.format(Locale.US,
                    "{\"gen\":\"2G GSM\",\"reg\":%b,\"cid\":\"%d\",\"pci\":-1,\"tac\":%d,\"arfcn\":%d,\"rsrp\":%d,\"rsrq\":2147483647,\"sinr\":2147483647,\"cqi\":-1,\"ta\":-1,\"dbm\":%d}",
                    reg, cid, lac, arfcn, dbm, dbm);
        }
        return null;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null) return;
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_STEP_COUNTER) {
            long totalSinceBoot = (long) event.values[0];
            if (lastHwStepTotal < 0L) {
                lastHwStepTotal = totalSinceBoot;
            } else if (totalSinceBoot > lastHwStepTotal) {
                long diff = totalSinceBoot - lastHwStepTotal;
                lastHwStepTotal = totalSinceBoot;
                if (diff > 0 && diff < 1000) {
                    recordStepsIncrement((int) diff);
                }
            }
        } else if (type == Sensor.TYPE_LINEAR_ACCELERATION) {
            float mag = (float) Math.sqrt(event.values[0]*event.values[0] + event.values[1]*event.values[1] + event.values[2]*event.values[2]);
            linearAccelMs2 = mag < 0.12f ? 0f : mag;
            totalGForce = 1.0f + (linearAccelMs2 / 9.80665f);
        } else if (type == Sensor.TYPE_ROTATION_VECTOR) {
            hasRotVec = true;
            float[] rotMatrix = new float[9];
            float[] orient = new float[3];
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values);
            SensorManager.getOrientation(rotMatrix, orient);
            azimuthDeg = (float) ((Math.toDegrees(orient[0]) + 360.0) % 360.0);
            pitchDeg = (float) Math.toDegrees(orient[1]);
            rollDeg = (float) Math.toDegrees(orient[2]);
        } else if (type == Sensor.TYPE_ACCELEROMETER) {
            System.arraycopy(event.values, 0, accelVals, 0, 3);
            hasAccel = true;

            gravityFilter[0] = 0.82f * gravityFilter[0] + 0.18f * accelVals[0];
            gravityFilter[1] = 0.82f * gravityFilter[1] + 0.18f * accelVals[1];
            gravityFilter[2] = 0.82f * gravityFilter[2] + 0.18f * accelVals[2];

            double totalMag = Math.sqrt(accelVals[0]*accelVals[0] + accelVals[1]*accelVals[1] + accelVals[2]*accelVals[2]);
            if (!hasLinearAccel) {
                float lx = accelVals[0] - gravityFilter[0];
                float ly = accelVals[1] - gravityFilter[1];
                float lz = accelVals[2] - gravityFilter[2];
                float linMag = (float) Math.sqrt(lx*lx + ly*ly + lz*lz);
                linearAccelMs2 = linMag < 0.16f ? 0f : linMag;
                totalGForce = (float) (totalMag / 9.80665);
            }

            if (!hasHwStepCounter) {
                long nowMs = System.currentTimeMillis();
                if (totalMag > 11.4 && prevAccelMag <= 11.4) {
                    accelPeakArmed = true;
                } else if (accelPeakArmed && totalMag < 9.6 && (nowMs - lastAccelStepTimeMs) >= 340L) {
                    accelPeakArmed = false;
                    lastAccelStepTimeMs = nowMs;
                    recordStepsIncrement(1);
                }
            }
            prevAccelMag = totalMag;

            if (!hasRotVec) computeFallbackOrientation();
        } else if (!hasRotVec && type == Sensor.TYPE_MAGNETIC_FIELD) {
            System.arraycopy(event.values, 0, magnetVals, 0, 3);
            hasMagnet = true;
            computeFallbackOrientation();
        } else if (type == Sensor.TYPE_PRESSURE) {
            baroPressureHpa = event.values[0];
            baroAltMeters = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, baroPressureHpa);
        }

        long now = System.currentTimeMillis();
        if (now - lastSensorPushMs >= 100L && webView != null) {
            lastSensorPushMs = now;
            final String js = String.format(Locale.US,
                    "if(window.onSensorTick) window.onSensorTick(%.2f, %.2f, %.1f, %.2f, %.2f, %d);",
                    rollDeg, pitchDeg, azimuthDeg, linearAccelMs2, totalGForce, sessionSteps);
            webView.evaluateJavascript(js, null);
        }
    }

    private void computeFallbackOrientation() {
        if (hasAccel && hasMagnet) {
            float[] r = new float[9];
            float[] i = new float[9];
            if (SensorManager.getRotationMatrix(r, i, accelVals, magnetVals)) {
                float[] orient = new float[3];
                SensorManager.getOrientation(r, orient);
                azimuthDeg = (float) ((Math.toDegrees(orient[0]) + 360.0) % 360.0);
                pitchDeg = (float) Math.toDegrees(orient[1]);
                rollDeg = (float) Math.toDegrees(orient[2]);
            }
        } else if (hasAccel) {
            double g = Math.sqrt(accelVals[0]*accelVals[0] + accelVals[1]*accelVals[1] + accelVals[2]*accelVals[2]);
            if (g > 0.1) {
                rollDeg = (float) Math.toDegrees(Math.atan2(accelVals[0], accelVals[2]));
                pitchDeg = (float) Math.toDegrees(Math.atan2(-accelVals[1], Math.sqrt(accelVals[0]*accelVals[0] + accelVals[2]*accelVals[2])));
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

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
        if (sensorManager != null) {
            Sensor stepCnt = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
            if (stepCnt != null) sensorManager.registerListener(this, stepCnt, SensorManager.SENSOR_DELAY_UI);
            Sensor linAcc = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
            if (linAcc != null) sensorManager.registerListener(this, linAcc, SensorManager.SENSOR_DELAY_UI);
            Sensor rot = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (rot != null) sensorManager.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI);
            Sensor acc = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) sensorManager.registerListener(this, acc, SensorManager.SENSOR_DELAY_UI);
            Sensor mag = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
            if (mag != null) sensorManager.registerListener(this, mag, SensorManager.SENSOR_DELAY_UI);
            Sensor baro = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE);
            if (baro != null) sensorManager.registerListener(this, baro, SensorManager.SENSOR_DELAY_NORMAL);
        }
        if (hasLocationPermission()) {
            startLocationAndGnss();
        }
        mainHandler.post(periodicRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(wifiScanReceiver); } catch (Exception ignored) {}
        if (sensorManager != null) sensorManager.unregisterListener(this);
        if (locationManager != null) {
            try { locationManager.unregisterGnssStatusCallback(gnssCallback); } catch (Exception ignored) {}
            try { locationManager.removeUpdates(locationListener); } catch (Exception ignored) {}
        }
        mainHandler.removeCallbacks(periodicRunnable);
    }

    private double probeTcpMs(String host, int port, int timeoutMs) {
        long t0 = System.nanoTime();
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return (System.nanoTime() - t0) / 1_000_000.0;
        } catch (SecurityException se) {
            return -2.0;
        } catch (Exception e) {
            return -1.0;
        } finally {
            if (s != null) {
                try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    public class AppBridge {
        @JavascriptInterface
        public void forceRefresh() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    triggerWifiScan();
                    requestFreshCellInfo();
                    pushAllTelemetryToWeb();
                }
            });
        }

        @JavascriptInterface
        public void setAutoScan(boolean active) {
            isScanning = active;
        }

        @JavascriptInterface
        public String getPedometerHistory() {
            return prefs.getString("pedo_history_v1", "{\"hours\":{},\"days\":{},\"months\":{},\"years\":{},\"totalAllTime\":0}");
        }

        @JavascriptInterface
        public void resetPedometerSession() {
            sessionSteps = 0L;
            accelPeakArmed = false;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (webView != null) {
                        final String js = String.format(Locale.US,
                                "if(window.onSensorTick) window.onSensorTick(%.2f, %.2f, %.1f, %.2f, %.2f, 0);",
                                rollDeg, pitchDeg, azimuthDeg, linearAccelMs2, totalGForce);
                        webView.evaluateJavascript(js, null);
                    }
                    pushAllTelemetryToWeb();
                    Toast.makeText(MainActivity.this, "Sesi Pedometer direset ke 0", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void addManualTestStep(int count) {
            recordStepsIncrement(count);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pushAllTelemetryToWeb();
                }
            });
        }

        @JavascriptInterface
        public void showExitMenu() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    showExitChoiceDialog();
                }
            });
        }

        @JavascriptInterface
        public void minimizeApp() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    moveTaskToBack(true);
                }
            });
        }

        @JavascriptInterface
        public void exitApp() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    exitAppCompletely();
                }
            });
        }

        @JavascriptInterface
        public void saveBtsLock(String jsonStr) {
            prefs.edit().putString("bts_gps_lock_v1", jsonStr).apply();
        }

        @JavascriptInterface
        public String loadBtsLock() {
            return prefs.getString("bts_gps_lock_v1", "");
        }

        @JavascriptInterface
        public void runNetworkDiag() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    String gwIp = "192.168.1.1";
                    try {
                        if (wifiManager != null) {
                            DhcpInfo dhcp = wifiManager.getDhcpInfo();
                            if (dhcp != null && dhcp.gateway != 0) gwIp = formatIntIp(dhcp.gateway);
                        }
                    } catch (Exception ignored) {}

                    List<Double> netRtts = new ArrayList<>();
                    int netLost = 0;
                    boolean noPerm = false;
                    for (int i = 0; i < 5; i++) {
                        double ms = probeTcpMs("1.1.1.1", 53, 1000);
                        if (ms == -2.0) { noPerm = true; break; }
                        if (ms < 0) ms = probeTcpMs("8.8.8.8", 53, 1000);
                        if (ms >= 0) netRtts.add(ms);
                        else netLost++;
                        try { Thread.sleep(90); } catch (InterruptedException ignored) {}
                    }

                    double gwMs = -1.0;
                    if (!noPerm && !"-".equals(gwIp)) {
                        gwMs = probeTcpMs(gwIp, 80, 600);
                        if (gwMs < 0) gwMs = probeTcpMs(gwIp, 53, 600);
                        if (gwMs < 0) gwMs = probeTcpMs(gwIp, 443, 600);
                    }

                    double avgMs = -1.0;
                    double jitterMs = 0.0;
                    if (!netRtts.isEmpty()) {
                        double sum = 0;
                        for (double v : netRtts) sum += v;
                        avgMs = sum / netRtts.size();
                        if (netRtts.size() > 1) {
                            double diffSum = 0;
                            for (int i = 1; i < netRtts.size(); i++) {
                                diffSum += Math.abs(netRtts.get(i) - netRtts.get(i - 1));
                            }
                            jitterMs = diffSum / (netRtts.size() - 1);
                        }
                    }
                    int lossPct = noPerm ? 100 : (netLost * 20);

                    final String resJson = String.format(Locale.US,
                            "{\"ok\":%b,\"noPerm\":%b,\"gwIp\":\"%s\",\"gwMs\":%.1f,\"inetMs\":%.1f,\"jitterMs\":%.1f,\"lossPct\":%d}",
                            !netRtts.isEmpty(), noPerm, escapeJson(gwIp), gwMs, avgMs, jitterMs, lossPct);

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (webView != null) {
                                webView.evaluateJavascript("if(window.onNetworkDiagResult) window.onNetworkDiagResult(" + resJson + ");", null);
                            }
                        }
                    });
                }
            }).start();
        }

        @JavascriptInterface
        public void saveVault(String jsonStr) {
            prefs.edit().putString("wifi_vault_json", jsonStr).apply();
        }

        @JavascriptInterface
        public String loadVault() {
            return prefs.getString("wifi_vault_json", "[]");
        }

        @JavascriptInterface
        public void copyToClipboard(final String label, final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText(label, text));
                        Toast.makeText(MainActivity.this, "Disalin: " + label, Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void openSystemWifiSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void saveFileToDownloads(final String baseName, final String content, final String mime) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String fileName = baseName + "_" + System.currentTimeMillis() + ".csv";
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                            values.put(MediaStore.Downloads.MIME_TYPE, mime);
                            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                            if (uri != null) {
                                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                                    if (out != null) out.write(content.getBytes(StandardCharsets.UTF_8));
                                }
                                Toast.makeText(MainActivity.this, "Tersimpan di Download: " + fileName, Toast.LENGTH_LONG).show();
                            }
                        } else {
                            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                            if (!dir.exists()) dir.mkdirs();
                            File file = new File(dir, fileName);
                            try (FileOutputStream fos = new FileOutputStream(file)) {
                                fos.write(content.getBytes(StandardCharsets.UTF_8));
                            }
                            Toast.makeText(MainActivity.this, "Tersimpan: " + file.getAbsolutePath(), Toast.LENGTH_LONG).show();
                        }
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Gagal menyimpan: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
    }
}
