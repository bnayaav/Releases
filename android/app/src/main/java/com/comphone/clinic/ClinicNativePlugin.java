package com.comphone.clinic;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.provider.CalendarContract;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.util.Base64;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

@CapacitorPlugin(
    name = "ClinicNative",
    permissions = {
        @Permission(strings = { Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE }, alias = "storage"),
        @Permission(strings = { Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR }, alias = "calendar")
    }
)
public class ClinicNativePlugin extends Plugin {

    private static final String DATA_FILE = "clinic.json";
    private static final String PREV_FILE = "clinic.prev.json";
    private static final int KEEP_DAILY = 60;

    // ---------- data storage ----------

    private File dataDir() {
        return getContext().getFilesDir();
    }

    private static String readFile(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        }
    }

    private static void writeAtomic(File target, byte[] bytes) throws Exception {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(dir, target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        if (target.exists() && !target.delete()) {
            throw new Exception("cannot replace " + target.getName());
        }
        if (!tmp.renameTo(target)) throw new Exception("rename failed");
    }

    private static boolean validJson(String s) {
        try {
            new JSONObject(s);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @PluginMethod
    public void load(PluginCall call) {
        JSObject ret = new JSObject();
        try {
            File main = new File(dataDir(), DATA_FILE);
            File prev = new File(dataDir(), PREV_FILE);
            String data = null;
            if (main.exists()) {
                String s = readFile(main);
                if (validJson(s)) data = s;
            }
            if (data == null && prev.exists()) {
                String s = readFile(prev);
                if (validJson(s)) {
                    data = s;
                    ret.put("recoveredFromPrev", true);
                }
            }
            ret.put("data", data);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("load failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void save(PluginCall call) {
        String data = call.getString("data");
        if (data == null || !validJson(data)) {
            call.reject("invalid data");
            return;
        }
        try {
            File main = new File(dataDir(), DATA_FILE);
            File prev = new File(dataDir(), PREV_FILE);
            if (main.exists()) {
                String old = readFile(main);
                if (validJson(old)) writeAtomic(prev, old.getBytes(StandardCharsets.UTF_8));
            }
            byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
            writeAtomic(main, bytes);
            JSObject ret = new JSObject();
            ret.put("ok", true);
            ret.put("publicBackup", writePublicBackup(bytes));
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("save failed: " + e.getMessage());
        }
    }

    // ---------- public automatic backup (survives uninstall) ----------

    private File publicBackupDir() {
        File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        return new File(docs, "ClinicBackup");
    }

    private boolean canWritePublic() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true;
        return getPermissionState("storage") == PermissionState.GRANTED;
    }

    private String writePublicBackup(byte[] bytes) {
        if (!canWritePublic()) return "no-permission";
        try {
            File dir = publicBackupDir();
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) return "no-dir";
            String day = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
            boolean okLatest = tryWrite(new File(dir, "clinic-latest.json"), bytes);
            boolean okDay = tryWrite(new File(dir, "clinic-" + day + ".json"), bytes);
            if (!okLatest && !okDay) {
                // files left by a previous install are not ours to overwrite - use a fresh name
                String alt = new SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(new Date());
                if (!tryWrite(new File(dir, "clinic-" + alt + ".json"), bytes)) return "write-failed";
            }
            prune(dir);
            return "ok";
        } catch (Exception e) {
            return "error:" + e.getMessage();
        }
    }

    private boolean tryWrite(File f, byte[] bytes) {
        try {
            if (f.exists() && !f.canWrite()) return false;
            try (FileOutputStream out = new FileOutputStream(f, false)) {
                out.write(bytes);
                out.getFD().sync();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void prune(File dir) {
        File[] files = dir.listFiles((d, name) -> name.matches("clinic-\\d{4}-\\d{2}-\\d{2}.*\\.json"));
        if (files == null || files.length <= KEEP_DAILY) return;
        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
        for (int i = 0; i < files.length - KEEP_DAILY; i++) {
            files[i].delete();
        }
    }

    @PluginMethod
    public void ensureStorage(PluginCall call) {
        if (canWritePublic()) {
            JSObject r = new JSObject();
            r.put("granted", true);
            call.resolve(r);
            return;
        }
        requestPermissionForAlias("storage", call, "storageCallback");
    }

    @PermissionCallback
    private void storageCallback(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", canWritePublic());
        call.resolve(r);
    }

    @PluginMethod
    public void backupInfo(PluginCall call) {
        JSObject r = new JSObject();
        File dir = publicBackupDir();
        r.put("path", "Documents/ClinicBackup");
        File[] files = dir.listFiles();
        r.put("count", files == null ? 0 : files.length);
        long last = 0;
        if (files != null) for (File f : files) last = Math.max(last, f.lastModified());
        r.put("lastModified", last);
        call.resolve(r);
    }

    // ---------- files / sharing / email ----------

    private File cacheOut() {
        File d = new File(getContext().getCacheDir(), "out");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String safeName(String n) {
        if (n == null || n.trim().isEmpty()) n = "file";
        return n.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private File pngsToPdf(org.json.JSONArray pages, String name) throws Exception {
        PdfDocument pdf = new PdfDocument();
        try {
            for (int i = 0; i < pages.length(); i++) {
                String b64 = pages.getString(i);
                int comma = b64.indexOf(',');
                if (b64.startsWith("data:") && comma > 0) b64 = b64.substring(comma + 1);
                byte[] img = Base64.decode(b64, Base64.DEFAULT);
                Bitmap bmp = BitmapFactory.decodeByteArray(img, 0, img.length);
                // A4 at 72dpi = 595x842 points
                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(595, 842, i + 1).create();
                PdfDocument.Page page = pdf.startPage(info);
                Canvas c = page.getCanvas();
                c.drawBitmap(bmp, null, new Rect(0, 0, 595, 842), null);
                pdf.finishPage(page);
                bmp.recycle();
            }
            File out = new File(cacheOut(), safeName(name));
            try (FileOutputStream fos = new FileOutputStream(out)) {
                pdf.writeTo(fos);
            }
            return out;
        } finally {
            pdf.close();
        }
    }

    /** files: [{name, mime, text?|base64?|pdfPages?:[pngDataUrl]}] */
    private ArrayList<Uri> buildFiles(JSArray files) throws Exception {
        ArrayList<Uri> uris = new ArrayList<>();
        if (files == null) return uris;
        String auth = getContext().getPackageName() + ".fileprovider";
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            String name = safeName(f.optString("name", "file"));
            File out;
            if (f.has("pdfPages")) {
                out = pngsToPdf(f.getJSONArray("pdfPages"), name);
            } else if (f.has("text")) {
                out = new File(cacheOut(), name);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(f.getString("text").getBytes(StandardCharsets.UTF_8));
                }
            } else {
                String b64 = f.optString("base64", "");
                int comma = b64.indexOf(',');
                if (b64.startsWith("data:") && comma > 0) b64 = b64.substring(comma + 1);
                out = new File(cacheOut(), name);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(Base64.decode(b64, Base64.DEFAULT));
                }
            }
            uris.add(FileProvider.getUriForFile(getContext(), auth, out));
        }
        return uris;
    }

    @PluginMethod
    public void send(PluginCall call) {
        try {
            String to = call.getString("to", "");
            String subject = call.getString("subject", "");
            String body = call.getString("body", "");
            String title = call.getString("title", "שליחה");
            boolean email = call.getBoolean("email", false);
            ArrayList<Uri> uris = buildFiles(call.getArray("files"));

            Intent intent;
            if (uris.size() > 1) {
                intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                intent.setType("*/*");
            } else if (uris.size() == 1) {
                intent = new Intent(Intent.ACTION_SEND);
                intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                JSONObject f = call.getArray("files").getJSONObject(0);
                intent.setType(f.optString("mime", "*/*"));
            } else {
                intent = new Intent(Intent.ACTION_SEND);
                intent.setType("text/plain");
            }
            if (email) {
                if (to != null && !to.isEmpty()) intent.putExtra(Intent.EXTRA_EMAIL, new String[] { to });
                intent.putExtra(Intent.EXTRA_SUBJECT, subject);
                if (uris.isEmpty()) intent.setType("message/rfc822");
            }
            if (body != null && !body.isEmpty()) intent.putExtra(Intent.EXTRA_TEXT, body);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            Intent chooser = Intent.createChooser(intent, title);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getActivity().startActivity(chooser);
            call.resolve();
        } catch (Exception e) {
            call.reject("send failed: " + e.getMessage());
        }
    }

    // ---------- app info / update ----------

    @PluginMethod
    public void appInfo(PluginCall call) {
        try {
            PackageInfo pi = getContext().getPackageManager().getPackageInfo(getContext().getPackageName(), 0);
            JSObject r = new JSObject();
            r.put("versionName", pi.versionName);
            long code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode;
            r.put("versionCode", code);
            r.put("sdk", Build.VERSION.SDK_INT);
            call.resolve(r);
        } catch (Exception e) {
            call.reject(e.getMessage());
        }
    }

    @PluginMethod
    public void openUrl(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(call.getString("url")));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getActivity().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject(e.getMessage());
        }
    }

    @PluginMethod
    public void downloadAndInstall(final PluginCall call) {
        final String url = call.getString("url");
        if (url == null) {
            call.reject("no url");
            return;
        }
        call.setKeepAlive(true);
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                File dir = new File(getContext().getCacheDir(), "update");
                if (!dir.exists()) dir.mkdirs();
                File apk = new File(dir, "update.apk");
                if (apk.exists()) apk.delete();

                String current = url;
                int redirects = 0;
                while (true) {
                    conn = (HttpURLConnection) new URL(current).openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(30000);
                    conn.setRequestProperty("User-Agent", "ClinicApp");
                    int code = conn.getResponseCode();
                    if (code >= 300 && code < 400 && redirects < 8) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        current = new URL(new URL(current), loc).toString();
                        redirects++;
                        continue;
                    }
                    if (code != 200) throw new Exception("HTTP " + code);
                    break;
                }
                long total = conn.getContentLengthLong();
                try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int lastPct = -1;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                JSObject p = new JSObject();
                                p.put("percent", pct);
                                notifyListeners("updateProgress", p);
                            }
                        }
                    }
                }
                Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", apk);
                Intent install = new Intent(Intent.ACTION_VIEW);
                install.setDataAndType(uri, "application/vnd.android.package-archive");
                install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                getActivity().startActivity(install);
                JSObject r = new JSObject();
                r.put("ok", true);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("download failed: " + e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
                call.setKeepAlive(false);
            }
        }).start();
    }

    // ---------- device calendar (syncs to Google Calendar through the phone's Google account) ----------

    private boolean hasCalendar() {
        return getPermissionState("calendar") == PermissionState.GRANTED;
    }

    @PluginMethod
    public void calendarPermission(PluginCall call) {
        if (hasCalendar()) {
            JSObject r = new JSObject();
            r.put("granted", true);
            call.resolve(r);
            return;
        }
        requestPermissionForAlias("calendar", call, "calendarCallback");
    }

    @PermissionCallback
    private void calendarCallback(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", hasCalendar());
        call.resolve(r);
    }

    @PluginMethod
    public void listCalendars(PluginCall call) {
        if (!hasCalendar()) {
            call.reject("no-permission");
            return;
        }
        String[] proj = {
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.CALENDAR_COLOR
        };
        JSArray arr = new JSArray();
        try (Cursor c = getContext().getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, proj, null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    int access = c.getInt(5);
                    if (access < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue;
                    JSObject o = new JSObject();
                    o.put("id", c.getLong(0));
                    o.put("name", c.getString(1));
                    o.put("account", c.getString(2));
                    o.put("type", c.getString(3));
                    o.put("primary", c.getInt(4) == 1);
                    o.put("color", String.format("#%06X", 0xFFFFFF & c.getInt(6)));
                    arr.put(o);
                }
            }
            JSObject r = new JSObject();
            r.put("calendars", arr);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("listCalendars failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void upsertEvent(PluginCall call) {
        if (!hasCalendar()) {
            call.reject("no-permission");
            return;
        }
        try {
            ContentResolver cr = getContext().getContentResolver();
            ContentValues v = new ContentValues();
            v.put(CalendarContract.Events.CALENDAR_ID, call.getLong("calendarId"));
            v.put(CalendarContract.Events.TITLE, call.getString("title", ""));
            v.put(CalendarContract.Events.DESCRIPTION, call.getString("description", ""));
            v.put(CalendarContract.Events.EVENT_LOCATION, call.getString("location", ""));
            v.put(CalendarContract.Events.DTSTART, call.getLong("start"));
            v.put(CalendarContract.Events.DTEND, call.getLong("end"));
            v.put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().getID());
            v.put(CalendarContract.Events.HAS_ALARM, 1);
            Long eventId = call.getLong("eventId");
            long id = -1;
            if (eventId != null && eventId > 0) {
                int n = cr.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), v, null, null);
                if (n > 0) id = eventId;
            }
            if (id < 0) {
                Uri u = cr.insert(CalendarContract.Events.CONTENT_URI, v);
                if (u == null) throw new Exception("insert failed");
                id = ContentUris.parseId(u);
                Integer remind = call.getInt("reminderMinutes", 30);
                if (remind != null && remind > 0) {
                    ContentValues rv = new ContentValues();
                    rv.put(CalendarContract.Reminders.EVENT_ID, id);
                    rv.put(CalendarContract.Reminders.MINUTES, remind);
                    rv.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
                    cr.insert(CalendarContract.Reminders.CONTENT_URI, rv);
                }
            }
            JSObject r = new JSObject();
            r.put("eventId", id);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("upsertEvent failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void deleteEvent(PluginCall call) {
        if (!hasCalendar()) {
            call.reject("no-permission");
            return;
        }
        try {
            Long id = call.getLong("eventId");
            int n = 0;
            if (id != null && id > 0) {
                n = getContext().getContentResolver().delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null);
            }
            JSObject r = new JSObject();
            r.put("deleted", n);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("deleteEvent failed: " + e.getMessage());
        }
    }

    /** Events (incl. recurring instances) in [from,to) from the given calendar ids. */
    @PluginMethod
    public void listEvents(PluginCall call) {
        if (!hasCalendar()) {
            call.reject("no-permission");
            return;
        }
        try {
            long from = call.getLong("from");
            long to = call.getLong("to");
            JSArray ids = call.getArray("calendarIds");
            java.util.HashSet<Long> allow = new java.util.HashSet<>();
            if (ids != null) for (int i = 0; i < ids.length(); i++) allow.add(ids.getLong(i));
            Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
            ContentUris.appendId(b, from);
            ContentUris.appendId(b, to);
            String[] proj = {
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.CALENDAR_ID,
                CalendarContract.Instances.AVAILABILITY,
                CalendarContract.Instances.STATUS
            };
            JSArray arr = new JSArray();
            try (Cursor c = getContext().getContentResolver().query(b.build(), proj, null, null, CalendarContract.Instances.BEGIN + " ASC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        if (!allow.isEmpty() && !allow.contains(c.getLong(5))) continue;
                        if (c.getInt(7) == CalendarContract.Instances.STATUS_CANCELED) continue;
                        JSObject o = new JSObject();
                        o.put("eventId", c.getLong(0));
                        o.put("title", c.getString(1));
                        o.put("begin", c.getLong(2));
                        o.put("end", c.getLong(3));
                        o.put("allDay", c.getInt(4) == 1);
                        o.put("calendarId", c.getLong(5));
                        o.put("free", c.getInt(6) == CalendarContract.Instances.AVAILABILITY_FREE);
                        arr.put(o);
                    }
                }
            }
            JSObject r = new JSObject();
            r.put("events", arr);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("listEvents failed: " + e.getMessage());
        }
    }
}
