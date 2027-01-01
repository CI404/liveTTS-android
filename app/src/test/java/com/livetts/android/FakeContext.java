package com.livetts.android;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.util.*;

/** Minimal in-memory Context for plain JVM unit tests (no Android runtime). */
public final class FakeContext extends Context {
    private final Map<String, SharedPreferences> prefs = new LinkedHashMap<>();
    private final File dir;
    public FakeContext(File dir) { this.dir = dir; }
    @Override public Context getApplicationContext() { return this; }
    @Override public File getFilesDir() { return dir; }
    @Override public Object getSystemService(String name) { return null; }
    @Override public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefs.computeIfAbsent(name == null ? "" : name, k -> new FakePrefs());
    }
    public SharedPreferences rawPrefs(String name) { return prefs.computeIfAbsent(name == null ? "" : name, k -> new FakePrefs()); }
    @Override public boolean bindService(android.content.Intent p0, android.content.ServiceConnection p1, int p2) { throw new UnsupportedOperationException(); }
    @Override public int checkCallingOrSelfPermission(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public int checkCallingOrSelfUriPermission(android.net.Uri p0, int p1) { throw new UnsupportedOperationException(); }
    @Override public int checkCallingPermission(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public int checkCallingUriPermission(android.net.Uri p0, int p1) { throw new UnsupportedOperationException(); }
    @Override public int checkPermission(java.lang.String p0, int p1, int p2) { throw new UnsupportedOperationException(); }
    @Override public int checkSelfPermission(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public int checkUriPermission(android.net.Uri p0, int p1, int p2, int p3) { throw new UnsupportedOperationException(); }
    @Override public int checkUriPermission(android.net.Uri p0, java.lang.String p1, java.lang.String p2, int p3, int p4, int p5) { throw new UnsupportedOperationException(); }
    @Override public void clearWallpaper() { throw new UnsupportedOperationException(); }
    @Override public android.content.Context createConfigurationContext(android.content.res.Configuration p0) { throw new UnsupportedOperationException(); }
    @Override public android.content.Context createContextForSplit(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public android.content.Context createDeviceProtectedStorageContext() { throw new UnsupportedOperationException(); }
    @Override public android.content.Context createDisplayContext(android.view.Display p0) { throw new UnsupportedOperationException(); }
    @Override public android.content.Context createPackageContext(java.lang.String p0, int p1) { throw new UnsupportedOperationException(); }
    @Override public java.lang.String[] databaseList() { throw new UnsupportedOperationException(); }
    @Override public boolean deleteDatabase(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public boolean deleteFile(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public boolean deleteSharedPreferences(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public void enforceCallingOrSelfPermission(java.lang.String p0, java.lang.String p1) { throw new UnsupportedOperationException(); }
    @Override public void enforceCallingOrSelfUriPermission(android.net.Uri p0, int p1, java.lang.String p2) { throw new UnsupportedOperationException(); }
    @Override public void enforceCallingPermission(java.lang.String p0, java.lang.String p1) { throw new UnsupportedOperationException(); }
    @Override public void enforceCallingUriPermission(android.net.Uri p0, int p1, java.lang.String p2) { throw new UnsupportedOperationException(); }
    @Override public void enforcePermission(java.lang.String p0, int p1, int p2, java.lang.String p3) { throw new UnsupportedOperationException(); }
    @Override public void enforceUriPermission(android.net.Uri p0, int p1, int p2, int p3, java.lang.String p4) { throw new UnsupportedOperationException(); }
    @Override public void enforceUriPermission(android.net.Uri p0, java.lang.String p1, java.lang.String p2, int p3, int p4, int p5, java.lang.String p6) { throw new UnsupportedOperationException(); }
    @Override public java.lang.String[] fileList() { throw new UnsupportedOperationException(); }
    @Override public android.content.pm.ApplicationInfo getApplicationInfo() { throw new UnsupportedOperationException(); }
    @Override public android.content.res.AssetManager getAssets() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getCacheDir() { throw new UnsupportedOperationException(); }
    @Override public java.lang.ClassLoader getClassLoader() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getCodeCacheDir() { throw new UnsupportedOperationException(); }
    @Override public android.content.ContentResolver getContentResolver() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getDataDir() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getDatabasePath(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public java.io.File getDir(java.lang.String p0, int p1) { throw new UnsupportedOperationException(); }
    @Override public java.io.File getExternalCacheDir() { throw new UnsupportedOperationException(); }
    @Override public java.io.File[] getExternalCacheDirs() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getExternalFilesDir(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public java.io.File[] getExternalFilesDirs(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public java.io.File[] getExternalMediaDirs() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getFileStreamPath(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public android.os.Looper getMainLooper() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getNoBackupFilesDir() { throw new UnsupportedOperationException(); }
    @Override public java.io.File getObbDir() { throw new UnsupportedOperationException(); }
    @Override public java.io.File[] getObbDirs() { throw new UnsupportedOperationException(); }
    @Override public java.lang.String getPackageCodePath() { throw new UnsupportedOperationException(); }
    @Override public android.content.pm.PackageManager getPackageManager() { throw new UnsupportedOperationException(); }
    @Override public java.lang.String getPackageName() { throw new UnsupportedOperationException(); }
    @Override public java.lang.String getPackageResourcePath() { throw new UnsupportedOperationException(); }
    @Override public android.content.res.Resources getResources() { throw new UnsupportedOperationException(); }
    @Override public java.lang.String getSystemServiceName(java.lang.Class<?> p0) { throw new UnsupportedOperationException(); }
    @Override public android.content.res.Resources.Theme getTheme() { throw new UnsupportedOperationException(); }
    @Override public android.graphics.drawable.Drawable getWallpaper() { throw new UnsupportedOperationException(); }
    @Override public int getWallpaperDesiredMinimumHeight() { throw new UnsupportedOperationException(); }
    @Override public int getWallpaperDesiredMinimumWidth() { throw new UnsupportedOperationException(); }
    @Override public void grantUriPermission(java.lang.String p0, android.net.Uri p1, int p2) { throw new UnsupportedOperationException(); }
    @Override public boolean isDeviceProtectedStorage() { throw new UnsupportedOperationException(); }
    @Override public boolean moveDatabaseFrom(android.content.Context p0, java.lang.String p1) { throw new UnsupportedOperationException(); }
    @Override public boolean moveSharedPreferencesFrom(android.content.Context p0, java.lang.String p1) { throw new UnsupportedOperationException(); }
    @Override public java.io.FileInputStream openFileInput(java.lang.String p0) { throw new UnsupportedOperationException(); }
    @Override public java.io.FileOutputStream openFileOutput(java.lang.String p0, int p1) { throw new UnsupportedOperationException(); }
    @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(java.lang.String p0, int p1, android.database.sqlite.SQLiteDatabase.CursorFactory p2) { throw new UnsupportedOperationException(); }
    @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(java.lang.String p0, int p1, android.database.sqlite.SQLiteDatabase.CursorFactory p2, android.database.DatabaseErrorHandler p3) { throw new UnsupportedOperationException(); }
    @Override public android.graphics.drawable.Drawable peekWallpaper() { throw new UnsupportedOperationException(); }
    @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver p0, android.content.IntentFilter p1) { throw new UnsupportedOperationException(); }
    @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver p0, android.content.IntentFilter p1, int p2) { throw new UnsupportedOperationException(); }
    @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver p0, android.content.IntentFilter p1, java.lang.String p2, android.os.Handler p3) { throw new UnsupportedOperationException(); }
    @Override public android.content.Intent registerReceiver(android.content.BroadcastReceiver p0, android.content.IntentFilter p1, java.lang.String p2, android.os.Handler p3, int p4) { throw new UnsupportedOperationException(); }
    @Override public void removeStickyBroadcast(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public void removeStickyBroadcastAsUser(android.content.Intent p0, android.os.UserHandle p1) { throw new UnsupportedOperationException(); }
    @Override public void revokeUriPermission(android.net.Uri p0, int p1) { throw new UnsupportedOperationException(); }
    @Override public void revokeUriPermission(java.lang.String p0, android.net.Uri p1, int p2) { throw new UnsupportedOperationException(); }
    @Override public void sendBroadcast(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public void sendBroadcast(android.content.Intent p0, java.lang.String p1) { throw new UnsupportedOperationException(); }
    @Override public void sendBroadcastAsUser(android.content.Intent p0, android.os.UserHandle p1) { throw new UnsupportedOperationException(); }
    @Override public void sendBroadcastAsUser(android.content.Intent p0, android.os.UserHandle p1, java.lang.String p2) { throw new UnsupportedOperationException(); }
    @Override public void sendOrderedBroadcast(android.content.Intent p0, java.lang.String p1) { throw new UnsupportedOperationException(); }
    @Override public void sendOrderedBroadcast(android.content.Intent p0, java.lang.String p1, android.content.BroadcastReceiver p2, android.os.Handler p3, int p4, java.lang.String p5, android.os.Bundle p6) { throw new UnsupportedOperationException(); }
    @Override public void sendOrderedBroadcastAsUser(android.content.Intent p0, android.os.UserHandle p1, java.lang.String p2, android.content.BroadcastReceiver p3, android.os.Handler p4, int p5, java.lang.String p6, android.os.Bundle p7) { throw new UnsupportedOperationException(); }
    @Override public void sendStickyBroadcast(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public void sendStickyBroadcastAsUser(android.content.Intent p0, android.os.UserHandle p1) { throw new UnsupportedOperationException(); }
    @Override public void sendStickyOrderedBroadcast(android.content.Intent p0, android.content.BroadcastReceiver p1, android.os.Handler p2, int p3, java.lang.String p4, android.os.Bundle p5) { throw new UnsupportedOperationException(); }
    @Override public void sendStickyOrderedBroadcastAsUser(android.content.Intent p0, android.os.UserHandle p1, android.content.BroadcastReceiver p2, android.os.Handler p3, int p4, java.lang.String p5, android.os.Bundle p6) { throw new UnsupportedOperationException(); }
    @Override public void setTheme(int p0) { throw new UnsupportedOperationException(); }
    @Override public void setWallpaper(android.graphics.Bitmap p0) { throw new UnsupportedOperationException(); }
    @Override public void setWallpaper(java.io.InputStream p0) { throw new UnsupportedOperationException(); }
    @Override public void startActivities(android.content.Intent[] p0) { throw new UnsupportedOperationException(); }
    @Override public void startActivities(android.content.Intent[] p0, android.os.Bundle p1) { throw new UnsupportedOperationException(); }
    @Override public void startActivity(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public void startActivity(android.content.Intent p0, android.os.Bundle p1) { throw new UnsupportedOperationException(); }
    @Override public android.content.ComponentName startForegroundService(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public boolean startInstrumentation(android.content.ComponentName p0, java.lang.String p1, android.os.Bundle p2) { throw new UnsupportedOperationException(); }
    @Override public void startIntentSender(android.content.IntentSender p0, android.content.Intent p1, int p2, int p3, int p4) { throw new UnsupportedOperationException(); }
    @Override public void startIntentSender(android.content.IntentSender p0, android.content.Intent p1, int p2, int p3, int p4, android.os.Bundle p5) { throw new UnsupportedOperationException(); }
    @Override public android.content.ComponentName startService(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public boolean stopService(android.content.Intent p0) { throw new UnsupportedOperationException(); }
    @Override public void unbindService(android.content.ServiceConnection p0) { throw new UnsupportedOperationException(); }
    @Override public void unregisterReceiver(android.content.BroadcastReceiver p0) { throw new UnsupportedOperationException(); }

    public static final class FakePrefs implements SharedPreferences {
        private final Map<String, Object> data = new LinkedHashMap<>();
        public Map<String, Object> data() { return data; }
        @Override public Map<String, ?> getAll() { return new LinkedHashMap<>(data); }
        @Override public String getString(String k, String d) { Object v = data.get(k); return v instanceof String ? (String) v : d; }
        @Override public Set<String> getStringSet(String k, Set<String> d) { Object v = data.get(k); return v instanceof Set ? (Set<String>) v : d; }
        @Override public int getInt(String k, int d) { Object v = data.get(k); return v instanceof Integer ? (Integer) v : d; }
        @Override public long getLong(String k, long d) { Object v = data.get(k); return v instanceof Long ? (Long) v : d; }
        @Override public float getFloat(String k, float d) { Object v = data.get(k); return v instanceof Float ? (Float) v : d; }
        @Override public boolean getBoolean(String k, boolean d) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : d; }
        @Override public boolean contains(String k) { return data.containsKey(k); }
        @Override public Editor edit() { return new Edit(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        private final class Edit implements Editor {
            private final Map<String, Object> put = new LinkedHashMap<>();
            private final Set<String> del = new LinkedHashSet<>();
            private boolean clearAll;
            @Override public Editor putString(String k, String v) { put.put(k, v); return this; }
            @Override public Editor putStringSet(String k, Set<String> v) { put.put(k, v); return this; }
            @Override public Editor putInt(String k, int v) { put.put(k, v); return this; }
            @Override public Editor putLong(String k, long v) { put.put(k, v); return this; }
            @Override public Editor putFloat(String k, float v) { put.put(k, v); return this; }
            @Override public Editor putBoolean(String k, boolean v) { put.put(k, v); return this; }
            @Override public Editor remove(String k) { del.add(k); return this; }
            @Override public Editor clear() { clearAll = true; return this; }
            @Override public boolean commit() { apply(); return true; }
            @Override public void apply() {
                if (clearAll) data.clear();
                for (String k : del) data.remove(k);
                data.putAll(put);
            }
        }
    }
}
