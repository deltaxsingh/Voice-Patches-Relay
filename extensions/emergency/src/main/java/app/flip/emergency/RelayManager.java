package app.flip.emergency;

import android.Manifest;
import android.app.AppOpsManager;
import android.app.NotificationManager;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Strictly manual / on-demand relay helper for Patched Google Voice + Morphe MicroG 8:
 *  - Probes Morphe MicroG 8, Stock Google Voice, Doze/FSI, HyperOS lists, and GSF android_id.
 *  - Applies one-tap "Fix Banner / Exemptions" for Patched Voice and Morphe MicroG 8 (never
 *    modifies Stock Google Voice).
 *  - Audits and grants all declared runtime permissions + AppOps via Shizuku.
 *  - Generates and executes on demand the exact MacroDroid + Shizuku wake sequence.
 *  - Builds a clean, copyable diagnostics snapshot.
 *
 * No background services, no daemon scripts, no automatic resume drift checks, and no wake locks.
 */
public final class RelayManager {
    private static final String TAG = "MorpheRelay";

    public static final String STOCK_VOICE_PKG = "com.google.android.apps.googlevoice";
    public static final String MIN_RECOMMENDED_MICROG = "8.0.2";
    public static final String MICROG_RELEASES_URL =
            "https://github.com/MorpheApp/morphe-microg/releases/latest";

    private static final String PERM_READ_PHONE_NUMBERS = "android.permission.READ_PHONE_NUMBERS";
    private static final String PERM_ANSWER_PHONE_CALLS = "android.permission.ANSWER_PHONE_CALLS";
    private static final String PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    private static final String PERM_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT";
    private static final String PERM_SHIZUKU_API_V23 = "moe.shizuku.manager.permission.API_V23";

    private static final String[] PHONE_GROUP_PERMISSIONS = {
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            PERM_READ_PHONE_NUMBERS,
            PERM_ANSWER_PHONE_CALLS,
    };

    private static final String[] CRITICAL_CALL_PERMISSIONS = {
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            PERM_READ_PHONE_NUMBERS,
            PERM_POST_NOTIFICATIONS,
    };

    @SuppressWarnings("deprecation")
    private static final String[] PREFERRED_ORDER_EXTRAS = {
            PERM_ANSWER_PHONE_CALLS,
            Manifest.permission.PROCESS_OUTGOING_CALLS,
            PERM_BLUETOOTH_CONNECT,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.GET_ACCOUNTS,
            Manifest.permission.CAMERA,
    };

    @SuppressWarnings("deprecation")
    private static final String[] FALLBACK_RUNTIME_PERMISSIONS = {
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            PERM_READ_PHONE_NUMBERS,
            PERM_ANSWER_PHONE_CALLS,
            Manifest.permission.PROCESS_OUTGOING_CALLS,
            PERM_POST_NOTIFICATIONS,
            PERM_BLUETOOTH_CONNECT,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.GET_ACCOUNTS,
            Manifest.permission.CAMERA,
    };

    private static final int MIN_MICROG_MAJOR = 8;
    private static final int MIN_MICROG_MINOR = 0;
    private static final int MIN_MICROG_PATCH = 2;

    private static final String KEY_MILLET = "MILLET_NO_RESTRICT_APP";
    private static final String KEY_GAME_ALLOWLIST = "com.miui.game.allowlist";
    private static final String KEY_AUROGON_ENABLE = "aurogon_enable";
    private static final String BROADCAST_CTRL_PREFIX = "broadcastctrl:";
    private static final String TRIGGER_RECEIVER_COMPONENT = "/org.microg.gms.gcm.TriggerReceiver";
    private static final String FALLBACK_RECONNECT_ACTION = "org.microg.gms.gcm.FORCE_TRY_RECONNECT";

    private static final long CMD_TIMEOUT_MS = 10_000L;

    public static final class OpResult {
        public final boolean success;
        public final String message;

        public OpResult(boolean success, String message) {
            this.success = success;
            this.message = message;
        }
    }

    public static final class HyperOsStatus {
        public final boolean milletOk;
        public final boolean aurogonOk;
        public final boolean gameAllowlistOk;

        public HyperOsStatus(boolean milletOk, boolean aurogonOk, boolean gameAllowlistOk) {
            this.milletOk = milletOk;
            this.aurogonOk = aurogonOk;
            this.gameAllowlistOk = gameAllowlistOk;
        }

        public boolean isProtected() {
            return milletOk && aurogonOk;
        }
    }

    public static final class PermissionAudit {
        public final List<String> declaredRuntime;
        public final List<String> missingRuntime;
        public final List<String> missingCallCore;
        public final List<String> missingCriticalCall;
        public final int phoneGroupTotal;
        public final int phoneGroupGranted;
        public final List<String> missingPhoneGroup;
        public final List<String> restrictedAppOps;
        final List<String> restrictedAppOpNames;
        public final String recordAudioAppOp;

        PermissionAudit(
                List<String> declaredRuntime,
                List<String> missingRuntime,
                List<String> missingCallCore,
                List<String> missingCriticalCall,
                int phoneGroupTotal,
                int phoneGroupGranted,
                List<String> missingPhoneGroup,
                List<String> restrictedAppOps,
                List<String> restrictedAppOpNames,
                String recordAudioAppOp) {
            this.declaredRuntime = declaredRuntime;
            this.missingRuntime = missingRuntime;
            this.missingCallCore = missingCallCore;
            this.missingCriticalCall = missingCriticalCall;
            this.phoneGroupTotal = phoneGroupTotal;
            this.phoneGroupGranted = phoneGroupGranted;
            this.missingPhoneGroup = missingPhoneGroup;
            this.restrictedAppOps = restrictedAppOps;
            this.restrictedAppOpNames = restrictedAppOpNames;
            this.recordAudioAppOp = recordAudioAppOp;
        }
    }

    private RelayManager() {
    }

    // region Health & probe helpers.

    /**
     * Probes whether Morphe MicroG 8's content providers can be acquired in the background.
     * MUST be called from a background thread (never the UI thread).
     */
    @SuppressWarnings("deprecation")
    public static boolean isMicroGReachable(Context context) {
        if (context == null) return false;
        String gmsPkg = PatchSettings.getGmsPackage(context);
        String[] authorities = {
                gmsPkg + ".auth.accounts",
                gmsPkg + ".chimera",
                gmsPkg + ".gsf.gservices",
        };
        PackageManager pm = context.getPackageManager();
        ContentResolver cr = context.getContentResolver();
        boolean anyDeclared = false;
        for (String auth : authorities) {
            try {
                if (pm.resolveContentProvider(auth, 0) == null) {
                    continue;
                }
            } catch (Throwable ignored) {
                continue;
            }
            anyDeclared = true;
            ContentProviderClient client = null;
            try {
                client = cr.acquireUnstableContentProviderClient(auth);
                if (client != null) {
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "MicroG probe failed for " + auth + ": " + t.getMessage());
            } finally {
                if (client != null) {
                    try {
                        if (Build.VERSION.SDK_INT >= 24) {
                            client.close();
                        } else {
                            client.release();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return !anyDeclared;
    }

    @SuppressWarnings("deprecation")
    public static String getAppVersionName(Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return null;
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                    ? pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                    : pm.getPackageInfo(pkg, 0);
            return pi != null && pi.versionName != null ? pi.versionName : "installed";
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    public static boolean isPackageEnabled(Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return false;
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                    ? pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                    : pm.getPackageInfo(pkg, 0);
            return pi != null && pi.applicationInfo != null && pi.applicationInfo.enabled;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isVersionAtLeast(String versionName, int minMajor, int minMinor, int minPatch) {
        if (versionName == null) return false;
        String s = versionName.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1).trim();
        }
        if (s.isEmpty() || !Character.isDigit(s.charAt(0))) {
            return false;
        }
        String[] parts = s.split("\\.");
        int[] parsed = new int[]{0, 0, 0};
        for (int i = 0; i < 3 && i < parts.length; i++) {
            String p = parts[i];
            int end = 0;
            while (end < p.length() && Character.isDigit(p.charAt(end))) {
                end++;
            }
            if (end == 0) break;
            try {
                parsed[i] = Integer.parseInt(p.substring(0, end));
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        if (parsed[0] != minMajor) return parsed[0] > minMajor;
        if (parsed[1] != minMinor) return parsed[1] > minMinor;
        return parsed[2] >= minPatch;
    }

    public static boolean isMicroGRecommendedVersion(Context context) {
        if (context == null) return false;
        String ver = getAppVersionName(context, PatchSettings.getGmsPackage(context));
        return isVersionAtLeast(ver, MIN_MICROG_MAJOR, MIN_MICROG_MINOR, MIN_MICROG_PATCH);
    }

    public static boolean isSelfIgnoringBatteryOptimizations(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean canUseFullScreenIntent(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < 34) return true;
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.canUseFullScreenIntent();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Background thread only: checks whether dumpsys deviceidle whitelist contains an exact package token. */
    public static boolean isPackageInDozeWhitelistViaShizuku(Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return false;
        Context ctx = appOrSelf(context);
        if (!ShizukuBridge.isRunning(ctx) || !ShizukuBridge.isAuthorized(ctx)) {
            return false;
        }
        String safePkg = sanitizePackage(pkg);
        if (safePkg.isEmpty()) return false;
        ShizukuBridge.ExecResult res = ShizukuBridge.exec(
                ctx, new String[]{"sh", "-c", "dumpsys deviceidle whitelist 2>/dev/null"}, 4_000L);
        if (res.exitCode != 0 || res.output == null || res.output.isEmpty()) {
            return false;
        }
        return containsWhitelistPackage(res.output, safePkg);
    }

    static boolean containsWhitelistPackage(String dumpsysOutput, String pkg) {
        if (dumpsysOutput == null || pkg == null || pkg.isEmpty()) return false;
        String[] lines = dumpsysOutput.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            String[] cols = line.split(",");
            for (String col : cols) {
                if (pkg.equals(col.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    public static String getGsfAndroidIdStatus() {
        try {
            Class<?> support = Class.forName("app.flip.microg.MicroGSupport");
            Object val = support.getMethod("getGsfAndroidIdStatus").invoke(null);
            if (val instanceof String && !((String) val).isEmpty()) {
                return (String) val;
            }
        } catch (Throwable ignored) {
        }
        return "unavailable";
    }

    /**
     * Reads Xiaomi HyperOS freezer/FCM settings (preferring Shizuku settings get when authorized,
     * falling back to ContentResolver). MUST be called from a background thread.
     */
    public static HyperOsStatus getHyperOsStatus(Context context) {
        if (context == null) return new HyperOsStatus(false, false, false);
        Context ctx = appOrSelf(context);
        String selfPkg = sanitizePackage(ctx.getPackageName());
        String gmsPkg = sanitizePackage(PatchSettings.getGmsPackage(ctx));
        String fcmAction = fcmReceiveAction(gmsPkg);

        String milletRaw = null;
        String gameRaw = null;
        String aurogonRaw = null;

        if (ShizukuBridge.isRunning(ctx) && ShizukuBridge.isAuthorized(ctx)) {
            String[] vals = readHyperOsSettingsViaShizuku(ctx);
            if (vals != null) {
                milletRaw = vals[0];
                gameRaw = vals[1];
                aurogonRaw = vals[2];
            }
        }

        if (milletRaw == null) milletRaw = readSystemSetting(ctx, KEY_MILLET);
        if (gameRaw == null) gameRaw = readSystemSetting(ctx, KEY_GAME_ALLOWLIST);
        if (aurogonRaw == null) aurogonRaw = readGlobalSetting(ctx, KEY_AUROGON_ENABLE);

        Set<String> milletApps = parseDelimitedSet(milletRaw, ",");
        boolean milletOk = milletApps.contains(selfPkg) && milletApps.contains(gmsPkg);

        Set<String> gameApps = parseDelimitedSet(gameRaw, "_");
        boolean gameOk = gameApps.contains(selfPkg) && gameApps.contains(gmsPkg);

        AurogonState aurogon = parseAurogon(aurogonRaw);
        boolean aurogonOk = aurogon.hasBroadcastCtrl
                && aurogon.enabled
                && aurogon.excludes.contains(selfPkg + "/" + fcmAction);

        return new HyperOsStatus(milletOk, aurogonOk, gameOk);
    }

    private static String readSystemSetting(Context ctx, String key) {
        try {
            return cleanSettingRaw(Settings.System.getString(ctx.getContentResolver(), key));
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String readGlobalSetting(Context ctx, String key) {
        try {
            return cleanSettingRaw(Settings.Global.getString(ctx.getContentResolver(), key));
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String[] readHyperOsSettingsViaShizuku(Context ctx) {
        String cmd = "printf '__M__=%s\\n' \"$(settings get system " + KEY_MILLET + " 2>/dev/null)\"; "
                + "printf '__G__=%s\\n' \"$(settings get system " + KEY_GAME_ALLOWLIST + " 2>/dev/null)\"; "
                + "printf '__A__=%s\\n' \"$(settings get global " + KEY_AUROGON_ENABLE + " 2>/dev/null)\"";
        ShizukuBridge.ExecResult res = ShizukuBridge.exec(ctx, new String[]{"sh", "-c", cmd}, 5_000L);
        if (res.exitCode != 0 || res.output == null) {
            return null;
        }
        String millet = "";
        String game = "";
        String aurogon = "";
        String[] lines = res.output.split("\\r?\\n");
        for (String line : lines) {
            if (line.startsWith("__M__=")) {
                millet = cleanSettingRaw(line.substring(6));
            } else if (line.startsWith("__G__=")) {
                game = cleanSettingRaw(line.substring(6));
            } else if (line.startsWith("__A__=")) {
                aurogon = cleanSettingRaw(line.substring(6));
            }
        }
        return new String[]{millet, game, aurogon};
    }

    // endregion

    // region HyperOS serializers (merge only).

    static String gmsVendorPrefix(String gmsPkg) {
        if (gmsPkg != null && gmsPkg.endsWith(".android.gms")) {
            return gmsPkg.substring(0, gmsPkg.length() - ".android.gms".length());
        }
        return "app.morphe";
    }

    static String fcmReceiveAction(String gmsPkg) {
        return gmsVendorPrefix(gmsPkg) + ".android.c2dm.intent.RECEIVE";
    }

    static String gmsReconnectAction(String gmsPkg) {
        return gmsVendorPrefix(gmsPkg) + ".gms.gcm.RECONNECT";
    }

    private static String cleanSettingRaw(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        return "null".equals(t) ? "" : t;
    }

    private static LinkedHashSet<String> parseDelimitedSet(String raw, String regexDelim) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        String cleaned = cleanSettingRaw(raw);
        if (cleaned.isEmpty()) return set;
        for (String part : cleaned.split(regexDelim, -1)) {
            String item = part.trim();
            if (!item.isEmpty()) {
                set.add(item);
            }
        }
        return set;
    }

    private static String joinStrings(Iterable<String> items, String delimiter) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            if (item == null || item.isEmpty()) continue;
            if (sb.length() > 0) sb.append(delimiter);
            sb.append(item);
        }
        return sb.toString();
    }

    static String mergeMillet(String raw, String selfPkg, String gmsPkg) {
        LinkedHashSet<String> set = parseDelimitedSet(raw, ",");
        if (!selfPkg.isEmpty()) set.add(selfPkg);
        if (!gmsPkg.isEmpty()) set.add(gmsPkg);
        return joinStrings(set, ", ");
    }

    static String mergeGameAllowlist(String raw, String selfPkg, String gmsPkg) {
        LinkedHashSet<String> set = parseDelimitedSet(raw, "_");
        if (!selfPkg.isEmpty()) set.add(selfPkg);
        if (!gmsPkg.isEmpty()) set.add(gmsPkg);
        return joinStrings(set, "_");
    }

    private static final class AurogonState {
        final boolean hasBroadcastCtrl;
        final boolean enabled;
        final LinkedHashSet<String> excludes;
        final List<String> otherFields;

        AurogonState(
                boolean hasBroadcastCtrl,
                boolean enabled,
                LinkedHashSet<String> excludes,
                List<String> otherFields) {
            this.hasBroadcastCtrl = hasBroadcastCtrl;
            this.enabled = enabled;
            this.excludes = excludes;
            this.otherFields = otherFields;
        }
    }

    private static AurogonState parseAurogon(String raw) {
        String cleaned = cleanSettingRaw(raw);
        LinkedHashSet<String> excludes = new LinkedHashSet<>();
        List<String> otherFields = new ArrayList<>();
        boolean hasBroadcastCtrl = false;
        boolean enabled = false;
        if (cleaned.isEmpty()) {
            return new AurogonState(false, false, excludes, otherFields);
        }
        String[] fields = cleaned.split(";", -1);
        for (String field : fields) {
            if (field.isEmpty()) continue;
            if (!field.startsWith(BROADCAST_CTRL_PREFIX)) {
                otherFields.add(field);
                continue;
            }
            String[] parts = field.split("#", -1);
            String header = parts[0];
            if (!(BROADCAST_CTRL_PREFIX + "true").equals(header)
                    && !(BROADCAST_CTRL_PREFIX + "false").equals(header)) {
                continue;
            }
            hasBroadcastCtrl = true;
            enabled = (BROADCAST_CTRL_PREFIX + "true").equals(header);
            for (int i = 1; i < parts.length; i++) {
                String entry = parts[i];
                String[] rule = entry.split("/", -1);
                if (rule.length == 2 && !rule[0].isEmpty() && !rule[1].isEmpty()) {
                    excludes.add(rule[0] + "/" + rule[1]);
                }
            }
        }
        return new AurogonState(hasBroadcastCtrl, enabled, excludes, otherFields);
    }

    private static String serializeAurogon(AurogonState state) {
        List<String> fields = new ArrayList<>();
        if (state.hasBroadcastCtrl) {
            StringBuilder bc = new StringBuilder(BROADCAST_CTRL_PREFIX).append(state.enabled);
            for (String entry : state.excludes) {
                bc.append('#').append(entry);
            }
            fields.add(bc.toString());
        }
        fields.addAll(state.otherFields);
        return joinStrings(fields, ";");
    }

    static String mergeAurogon(String raw, String selfPkg, String fcmAction) {
        AurogonState cur = parseAurogon(raw);
        LinkedHashSet<String> excludes = new LinkedHashSet<>(cur.excludes);
        if (!selfPkg.isEmpty() && !fcmAction.isEmpty()) {
            excludes.add(selfPkg + "/" + fcmAction);
        }
        return serializeAurogon(new AurogonState(!excludes.isEmpty(), true, excludes, cur.otherFields));
    }

    private static String shellQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    // endregion

    // region Runtime permission audit & one-tap Shizuku Grant All.

    public static String shortPermName(String perm) {
        if (perm == null) return "";
        String prefix = "android.permission.";
        return perm.startsWith(prefix) ? perm.substring(prefix.length()) : perm;
    }

    private static List<String> shortPermNames(List<String> perms) {
        List<String> out = new ArrayList<>(perms.size());
        for (String p : perms) {
            out.add(shortPermName(p));
        }
        return out;
    }

    private static boolean isSupportedOnCurrentSdk(String perm) {
        if (perm == null || perm.isEmpty()) return false;
        if (PERM_SHIZUKU_API_V23.equals(perm)) return false;
        if (PERM_POST_NOTIFICATIONS.equals(perm) && Build.VERSION.SDK_INT < 33) return false;
        if (PERM_BLUETOOTH_CONNECT.equals(perm) && Build.VERSION.SDK_INT < 31) return false;
        if ((PERM_READ_PHONE_NUMBERS.equals(perm) || PERM_ANSWER_PHONE_CALLS.equals(perm))
                && Build.VERSION.SDK_INT < 26) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 33
                && (Manifest.permission.READ_EXTERNAL_STORAGE.equals(perm)
                || Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(perm))) {
            return false;
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private static boolean isDangerousPermission(PackageManager pm, String perm) {
        try {
            PermissionInfo info = pm.getPermissionInfo(perm, 0);
            if (info == null) return false;
            int base = Build.VERSION.SDK_INT >= 28
                    ? info.getProtection()
                    : (info.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE);
            return base == PermissionInfo.PROTECTION_DANGEROUS;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isPermissionGranted(Context ctx, String perm) {
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    public static List<String> getDeclaredRuntimePermissions(Context context, boolean includeOptional) {
        List<String> result = new ArrayList<>();
        if (context == null) return result;
        Context ctx = appOrSelf(context);
        String selfPkg = ctx.getPackageName();
        PackageManager pm = ctx.getPackageManager();
        LinkedHashSet<String> rawDangerous = new LinkedHashSet<>();
        boolean loadedFromManifest = false;

        try {
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                    ? pm.getPackageInfo(selfPkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS))
                    : pm.getPackageInfo(selfPkg, PackageManager.GET_PERMISSIONS);
            if (pi != null && pi.requestedPermissions != null) {
                loadedFromManifest = true;
                for (String perm : pi.requestedPermissions) {
                    if (!isSupportedOnCurrentSdk(perm)) continue;
                    if (!includeOptional && Manifest.permission.CAMERA.equals(perm)) continue;
                    if (isDangerousPermission(pm, perm)) {
                        rawDangerous.add(perm);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed reading declared runtime permissions: " + t.getMessage());
        }

        if (!loadedFromManifest) {
            for (String perm : FALLBACK_RUNTIME_PERMISSIONS) {
                if (!isSupportedOnCurrentSdk(perm)) continue;
                if (!includeOptional && Manifest.permission.CAMERA.equals(perm)) continue;
                rawDangerous.add(perm);
            }
        }

        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        for (String perm : CRITICAL_CALL_PERMISSIONS) {
            if (rawDangerous.contains(perm)) ordered.add(perm);
        }
        for (String perm : PREFERRED_ORDER_EXTRAS) {
            if (rawDangerous.contains(perm)) ordered.add(perm);
        }
        for (String perm : rawDangerous) {
            ordered.add(perm);
        }
        result.addAll(ordered);
        return result;
    }

    @SuppressWarnings("deprecation")
    public static List<String> getDeclaredPhoneGroupPermissions(Context context) {
        List<String> result = new ArrayList<>();
        if (context == null) return result;
        Context ctx = appOrSelf(context);
        String selfPkg = ctx.getPackageName();
        PackageManager pm = ctx.getPackageManager();
        Set<String> requested = null;
        try {
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                    ? pm.getPackageInfo(selfPkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS))
                    : pm.getPackageInfo(selfPkg, PackageManager.GET_PERMISSIONS);
            if (pi != null && pi.requestedPermissions != null) {
                requested = new LinkedHashSet<>(Arrays.asList(pi.requestedPermissions));
            }
        } catch (Throwable ignored) {
        }

        if (requested != null) {
            for (String perm : PHONE_GROUP_PERMISSIONS) {
                if (isSupportedOnCurrentSdk(perm) && requested.contains(perm)) {
                    result.add(perm);
                }
            }
        } else {
            result.add(Manifest.permission.CALL_PHONE);
            result.add(Manifest.permission.READ_PHONE_STATE);
            if (Build.VERSION.SDK_INT >= 26) {
                result.add(PERM_READ_PHONE_NUMBERS);
                result.add(PERM_ANSWER_PHONE_CALLS);
            }
        }
        return result;
    }

    public static List<String> getMissingPhoneGroupPermissions(Context context) {
        List<String> missing = new ArrayList<>();
        if (context == null || Build.VERSION.SDK_INT < 23) return missing;
        Context ctx = appOrSelf(context);
        for (String perm : getDeclaredPhoneGroupPermissions(ctx)) {
            if (!isPermissionGranted(ctx, perm)) {
                missing.add(perm);
            }
        }
        return missing;
    }

    @SuppressWarnings("deprecation")
    private static int checkAppOpMode(Context ctx, AppOpsManager aom, String op) {
        if (aom == null || op == null || op.isEmpty() || Build.VERSION.SDK_INT < 23) {
            return -1;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                return aom.unsafeCheckOpRawNoThrow(op, Process.myUid(), ctx.getPackageName());
            }
            return aom.checkOpNoThrow(op, Process.myUid(), ctx.getPackageName());
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String appOpModeLabel(int mode) {
        if (mode == AppOpsManager.MODE_ALLOWED) return "allowed";
        if (mode == AppOpsManager.MODE_IGNORED) return "ignored";
        if (mode == AppOpsManager.MODE_ERRORED) return "errored";
        if (mode == AppOpsManager.MODE_DEFAULT) return "default";
        if (Build.VERSION.SDK_INT >= 29 && mode == AppOpsManager.MODE_FOREGROUND) return "foreground";
        if (mode < 0) return "unknown";
        return "mode=" + mode;
    }

    public static PermissionAudit auditPermissions(Context context) {
        if (context == null) {
            return new PermissionAudit(
                    new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
                    0, 0, new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), "unknown");
        }
        Context ctx = appOrSelf(context);
        List<String> declaredAll = getDeclaredRuntimePermissions(ctx, true);
        List<String> callCore = getDeclaredRuntimePermissions(ctx, false);
        Set<String> callCoreSet = new LinkedHashSet<>(callCore);
        Set<String> criticalSet = new LinkedHashSet<>(Arrays.asList(CRITICAL_CALL_PERMISSIONS));

        List<String> missingAll = new ArrayList<>();
        List<String> missingCore = new ArrayList<>();
        List<String> missingCritical = new ArrayList<>();
        for (String perm : declaredAll) {
            if (!isPermissionGranted(ctx, perm)) {
                missingAll.add(perm);
                if (callCoreSet.contains(perm)) missingCore.add(perm);
                if (criticalSet.contains(perm)) missingCritical.add(perm);
            }
        }

        List<String> phonePerms = getDeclaredPhoneGroupPermissions(ctx);
        List<String> missingPhone = new ArrayList<>();
        int phoneGranted = 0;
        for (String perm : phonePerms) {
            if (isPermissionGranted(ctx, perm)) {
                phoneGranted++;
            } else {
                missingPhone.add(perm);
            }
        }

        List<String> restrictedOps = new ArrayList<>();
        List<String> restrictedOpNames = new ArrayList<>();
        String recAudioOpLabel = "unknown";
        if (Build.VERSION.SDK_INT >= 23) {
            AppOpsManager aom = null;
            try {
                aom = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            } catch (Throwable ignored) {
            }
            if (aom != null) {
                String recOp = AppOpsManager.permissionToOp(Manifest.permission.RECORD_AUDIO);
                recAudioOpLabel = appOpModeLabel(checkAppOpMode(ctx, aom, recOp));
                for (String perm : callCore) {
                    if (!isPermissionGranted(ctx, perm)) continue;
                    String op = AppOpsManager.permissionToOp(perm);
                    if (op == null || op.isEmpty()) continue;
                    int mode = checkAppOpMode(ctx, aom, op);
                    if (mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED) {
                        restrictedOps.add(shortPermName(perm) + " (" + appOpModeLabel(mode) + ")");
                        restrictedOpNames.add(op);
                    }
                }
            }
        }

        return new PermissionAudit(
                declaredAll,
                missingAll,
                missingCore,
                missingCritical,
                phonePerms.size(),
                phoneGranted,
                missingPhone,
                restrictedOps,
                restrictedOpNames,
                recAudioOpLabel);
    }

    /**
     * Grants all declared runtime permissions + mapped AppOps to this app via Shizuku
     * (resolving Android Phone-group partial grants), and verifies each permission before and after.
     */
    public static OpResult grantAllPermissionsViaShizuku(Context context, boolean includeOptional) {
        if (context == null) return new OpResult(false, "Context unavailable");
        Context ctx = appOrSelf(context);
        if (!ShizukuBridge.isRunning(ctx)) {
            return new OpResult(false, "Shizuku is not running. Start Shizuku first.");
        }
        if (!ShizukuBridge.isAuthorized(ctx)) {
            return new OpResult(false, "Shizuku is not authorized. Grant permission first.");
        }

        String selfPkg = sanitizePackage(ctx.getPackageName());
        boolean xiaomi = PatchSettings.isXiaomiDevice();
        PermissionAudit before = auditPermissions(ctx);
        LinkedHashSet<String> targetSet = new LinkedHashSet<>(getDeclaredRuntimePermissions(ctx, includeOptional));
        for (String p : FALLBACK_RUNTIME_PERMISSIONS) {
            if (!isSupportedOnCurrentSdk(p)) continue;
            if (!includeOptional && Manifest.permission.CAMERA.equals(p)) continue;
            targetSet.add(p);
        }
        List<String> targets = new ArrayList<>(targetSet);
        List<String> verifyTargets = getDeclaredRuntimePermissions(ctx, includeOptional);

        Set<String> beforeMissingSet = new LinkedHashSet<>(before.missingRuntime);
        LinkedHashSet<String> opsToAllow = new LinkedHashSet<>(before.restrictedAppOpNames);
        if (Build.VERSION.SDK_INT >= 23) {
            for (String perm : targets) {
                try {
                    String op = AppOpsManager.permissionToOp(perm);
                    if (op != null && !op.isEmpty()) {
                        opsToAllow.add(op);
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String perm : targets) {
            String safePerm = sanitizePermission(perm);
            if (safePerm.isEmpty()) continue;
            sb.append("out=$(pm grant --user 0 ").append(shellQuote(selfPkg)).append(' ')
                    .append(shellQuote(safePerm)).append(" 2>&1) || ")
                    .append("out=$(pm grant ").append(shellQuote(selfPkg)).append(' ')
                    .append(shellQuote(safePerm)).append(" 2>&1) || ")
                    .append("echo ").append(shellQuote("ERR:" + safePerm + ":")).append("\"$out\"; ");
        }

        for (String op : opsToAllow) {
            String safeOp = sanitizeOpName(op);
            if (!safeOp.isEmpty()) {
                sb.append("cmd appops set ").append(shellQuote(selfPkg)).append(' ')
                        .append(shellQuote(safeOp)).append(" allow 2>/dev/null; ");
            }
        }
        sb.append("cmd appops set ").append(selfPkg).append(" USE_FULL_SCREEN_INTENT allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(selfPkg).append(" WAKE_LOCK allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(selfPkg).append(" START_FOREGROUND allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(selfPkg).append(" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>/dev/null; ");
        if (xiaomi) {
            sb.append("cmd appops set ").append(selfPkg).append(" 10008 allow 2>/dev/null; ");
            sb.append("cmd appops set ").append(selfPkg).append(" 10021 allow 2>/dev/null; ");
        }
        sb.append("true");

        ShizukuBridge.ExecResult res = ShizukuBridge.exec(ctx, new String[]{"sh", "-c", sb.toString()}, CMD_TIMEOUT_MS);
        String rawOut = res.output == null ? "" : res.output.trim();

        PermissionAudit after = auditPermissions(ctx);
        List<String> newlyGranted = new ArrayList<>();
        List<String> stillMissing = new ArrayList<>();
        for (String perm : verifyTargets) {
            boolean grantedAfter = isPermissionGranted(ctx, perm);
            if (!grantedAfter) {
                stillMissing.add(perm);
            } else if (beforeMissingSet.contains(perm)) {
                newlyGranted.add(perm);
            }
        }

        Log.w(TAG, "GrantAll audit: beforeMissing=" + joinStrings(shortPermNames(before.missingRuntime), ",")
                + " newlyGranted=" + joinStrings(shortPermNames(newlyGranted), ",")
                + " stillMissing=" + joinStrings(shortPermNames(stillMissing), ",")
                + " recAudioOp=" + after.recordAudioAppOp
                + " restrictedAppOps=" + joinStrings(after.restrictedAppOps, ",")
                + (rawOut.isEmpty() ? "" : " errors=" + rawOut));

        if (stillMissing.isEmpty() && after.restrictedAppOps.isEmpty()) {
            String msg;
            if (newlyGranted.isEmpty()) {
                msg = "All " + verifyTargets.size() + " permissions already granted and verified"
                        + " (mic AppOp: " + after.recordAudioAppOp + ")";
            } else {
                msg = "Granted " + newlyGranted.size() + " permission(s): "
                        + joinStrings(shortPermNames(newlyGranted), ", ")
                        + " (all " + verifyTargets.size() + " verified)";
            }
            record(ctx, msg);
            return new OpResult(true, msg);
        }

        if (!stillMissing.isEmpty()) {
            StringBuilder err = new StringBuilder();
            if (!newlyGranted.isEmpty()) {
                err.append("Granted ").append(newlyGranted.size()).append(", still missing: ");
            } else {
                err.append("Still missing permissions: ");
            }
            err.append(joinStrings(shortPermNames(stillMissing), ", "));
            boolean secEx = rawOut.contains("SecurityException") || rawOut.contains("GRANT_RUNTIME_PERMISSIONS");
            if (xiaomi) {
                err.append(". On Xiaomi/HyperOS, enable Developer options \u2192 USB debugging (Security settings) for Shizuku pm grant, or tap 'Request via Android'.");
            } else if (secEx) {
                err.append(". Shell pm grant was blocked by the OS; tap 'Request via Android'.");
            }
            String finalMsg = err.toString();
            record(ctx, finalMsg);
            return new OpResult(false, finalMsg);
        }

        String opMsg = "Permissions granted, but OS AppOps still restricts: "
                + joinStrings(after.restrictedAppOps, ", ")
                + ". Check App Info \u2192 Permissions / Other permissions.";
        record(ctx, opMsg);
        return new OpResult(false, opMsg);
    }

    // endregion

    // region One-tap Fix Banner / Exemptions (manual only; never touches Stock Voice).

    static String buildFixBannerAndExemptionsCommand(
            String selfPkg,
            String gmsPkg,
            boolean gmsInstalled,
            boolean xiaomi,
            String[] currentHyperOsValues) {
        StringBuilder sb = new StringBuilder();
        appendCoreExemptions(sb, selfPkg, xiaomi);
        if (gmsInstalled && !gmsPkg.isEmpty()) {
            appendCoreExemptions(sb, gmsPkg, xiaomi);
        }

        if (xiaomi && currentHyperOsValues != null) {
            String fcmAction = fcmReceiveAction(gmsPkg);
            String milletCur = currentHyperOsValues[0];
            String milletNew = mergeMillet(milletCur, selfPkg, gmsInstalled ? gmsPkg : "");
            if (!milletCur.equals(milletNew) && !milletNew.isEmpty()) {
                sb.append("settings put system ").append(KEY_MILLET).append(' ')
                        .append(shellQuote(milletNew)).append(" 2>/dev/null; ");
            }

            String gameCur = currentHyperOsValues[1];
            String gameNew = mergeGameAllowlist(gameCur, selfPkg, gmsInstalled ? gmsPkg : "");
            if (!gameCur.equals(gameNew) && !gameNew.isEmpty()) {
                sb.append("settings put system ").append(KEY_GAME_ALLOWLIST).append(' ')
                        .append(shellQuote(gameNew)).append(" 2>/dev/null; ");
            }

            String aurogonCur = currentHyperOsValues[2];
            String aurogonNew = mergeAurogon(aurogonCur, selfPkg, fcmAction);
            if (!aurogonCur.equals(aurogonNew) && !aurogonNew.isEmpty()) {
                sb.append("settings put global ").append(KEY_AUROGON_ENABLE).append(' ')
                        .append(shellQuote(aurogonNew)).append(" 2>/dev/null; ");
            }
        }
        sb.append("true");
        return sb.toString();
    }

    private static void appendCoreExemptions(StringBuilder sb, String pkg, boolean xiaomi) {
        sb.append("dumpsys deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
        sb.append("cmd deviceidle except-idle-whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
        sb.append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow 2>/dev/null; ");
        sb.append("am set-standby-bucket ").append(pkg).append(" active 2>/dev/null; ");
        sb.append("cmd app_hibernation set-state ").append(pkg).append(" false 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>/dev/null; ");
        sb.append("(pm grant --user 0 ").append(pkg).append(" android.permission.POST_NOTIFICATIONS")
                .append(" || pm grant ").append(pkg).append(" android.permission.POST_NOTIFICATIONS) >/dev/null 2>&1; ");
        sb.append("cmd appops set ").append(pkg).append(" WAKE_LOCK allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" USE_FULL_SCREEN_INTENT allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" START_FOREGROUND allow 2>/dev/null; ");
        sb.append("cmd appops set ").append(pkg).append(" SCHEDULE_EXACT_ALARM allow 2>/dev/null; ");
        sb.append("(cmd package unstop --user 0 ").append(pkg)
                .append(" || cmd package unstop ").append(pkg).append(") >/dev/null 2>&1; ");
        if (xiaomi) {
            sb.append("cmd appops set ").append(pkg).append(" 10008 allow 2>/dev/null; ");
            sb.append("cmd appops set ").append(pkg).append(" 10021 allow 2>/dev/null; ");
        }
    }

    /**
     * Fixes the non-dismissible "Check your settings, you may not be receiving phone calls" banner
     * and applies Doze/AppOps/standby/HyperOS exemptions to Patched Voice and Morphe MicroG 8.
     * Never modifies Stock Google Voice.
     */
    public static OpResult fixBannerAndExemptionsViaShizuku(Context context) {
        if (context == null) return new OpResult(false, "Context unavailable");
        Context ctx = appOrSelf(context);
        if (!ShizukuBridge.isRunning(ctx)) {
            return new OpResult(false, "Shizuku is not running. Start Shizuku first.");
        }
        if (!ShizukuBridge.isAuthorized(ctx)) {
            return new OpResult(false, "Shizuku is not authorized. Grant permission first.");
        }

        String selfPkg = sanitizePackage(ctx.getPackageName());
        String gmsPkg = sanitizePackage(PatchSettings.getGmsPackage(ctx));
        boolean gmsInstalled = getAppVersionName(ctx, gmsPkg) != null;
        boolean xiaomi = PatchSettings.isXiaomiDevice();
        String[] curHyperOs = xiaomi ? readHyperOsSettingsViaShizuku(ctx) : null;

        String cmd = buildFixBannerAndExemptionsCommand(selfPkg, gmsPkg, gmsInstalled, xiaomi, curHyperOs);
        ShizukuBridge.ExecResult res = ShizukuBridge.exec(ctx, new String[]{"sh", "-c", cmd}, CMD_TIMEOUT_MS);
        if (res.exitCode != 0) {
            String err = "Fix Banner / Exemptions exited " + res.exitCode
                    + (res.output.isEmpty() ? "" : ": " + res.output);
            record(ctx, err);
            return new OpResult(false, err);
        }

        String msg = "Applied exemptions to "
                + (gmsInstalled ? (selfPkg + " + " + gmsPkg) : selfPkg)
                + (xiaomi ? " (incl. HyperOS 10008/10021, MILLET, aurogon)" : "");
        record(ctx, msg);
        return new OpResult(true, msg);
    }

    // endregion

    // region MacroDroid Shizuku wake script & on-demand test.

    /**
     * Exact verified MacroDroid Shizuku shell script, dynamically populated with the active
     * package name and Morphe MicroG 8 package.
     */
    public static String buildMacroDroidWakeScript(Context context) {
        String selfPkg = context != null ? sanitizePackage(context.getPackageName()) : "";
        String gmsPkg = context != null ? sanitizePackage(PatchSettings.getGmsPackage(context)) : PatchSettings.DEFAULT_GMS_PACKAGE;
        return buildMacroDroidWakeScriptForPackages(selfPkg, gmsPkg);
    }

    static String buildMacroDroidWakeScriptForPackages(String selfPkg, String gmsPkg) {
        String reconnectAction = gmsReconnectAction(gmsPkg);
        return "PKG=\"" + selfPkg + "\"\n"
                + "GMS=\"" + gmsPkg + "\"\n"
                + "cmd package unstop --user 0 \"$PKG\"\n"
                + "cmd deviceidle tempwhitelist -d 20000 \"$GMS\"\n"
                + "cmd deviceidle tempwhitelist -d 20000 \"$PKG\"\n"
                + "if [ -z \"$(pidof \"$PKG\" 2>/dev/null)\" ]; then\n"
                + "  content call --user 0 --uri \"content://${PKG}.shizuku\" --method ping >/dev/null 2>&1\n"
                + "fi\n"
                + "if [ -n \"$(pidof \"${GMS}:persistent\" 2>/dev/null)\" ]; then\n"
                + "  am broadcast --user 0 -f 0x00000020 -a " + reconnectAction
                + " -n \"${GMS}" + TRIGGER_RECEIVER_COMPONENT + "\"\n"
                + "else\n"
                + "  am broadcast --user 0 -f 0x00000020 -a " + FALLBACK_RECONNECT_ACTION
                + " -n \"${GMS}" + TRIGGER_RECEIVER_COMPONENT + "\"\n"
                + "fi";
    }

    static String buildTestWakeCommand(String selfPkg, String gmsPkg) {
        String reconnectAction = gmsReconnectAction(gmsPkg);
        return "PKG=\"" + selfPkg + "\"\n"
                + "GMS=\"" + gmsPkg + "\"\n"
                + "unstop_out=$(cmd package unstop --user 0 \"$PKG\" 2>&1)\n"
                + "unstop_rc=$?\n"
                + "cmd deviceidle tempwhitelist -d 20000 \"$GMS\" >/dev/null 2>&1\n"
                + "cmd deviceidle tempwhitelist -d 20000 \"$PKG\" >/dev/null 2>&1\n"
                + "self_pid_before=$(pidof \"$PKG\" 2>/dev/null | tr '\\n' ' ')\n"
                + "if [ -z \"$self_pid_before\" ]; then\n"
                + "  content call --user 0 --uri \"content://${PKG}.shizuku\" --method ping >/dev/null 2>&1\n"
                + "  ping_status='ran (process was dead)'\n"
                + "else\n"
                + "  ping_status='skipped (already alive)'\n"
                + "fi\n"
                + "self_pid_after=$(pidof \"$PKG\" 2>/dev/null | tr '\\n' ' ')\n"
                + "gms_pers_before=$(pidof \"${GMS}:persistent\" 2>/dev/null | tr '\\n' ' ')\n"
                + "if [ -n \"$gms_pers_before\" ]; then\n"
                + "  bcast_action=\"" + reconnectAction + "\"\n"
                + "else\n"
                + "  bcast_action=\"" + FALLBACK_RECONNECT_ACTION + "\"\n"
                + "fi\n"
                + "bcast_out=$(am broadcast --user 0 -f 0x00000020 -a \"$bcast_action\" -n \"${GMS}" + TRIGGER_RECEIVER_COMPONENT + "\" 2>&1)\n"
                + "bcast_rc=$?\n"
                + "gms_pers_after=$(pidof \"${GMS}:persistent\" 2>/dev/null | tr '\\n' ' ')\n"
                + "printf 'unstop (%s): rc=%s %s\\n' \"$PKG\" \"$unstop_rc\" \"$(printf '%s' \"$unstop_out\" | tr '\\n' ' ')\"\n"
                + "printf 'tempwhitelist: %s + %s (20000ms)\\n' \"$GMS\" \"$PKG\"\n"
                + "printf 'self_pid: %s (ping: %s)\\n' \"${self_pid_after:-none}\" \"$ping_status\"\n"
                + "printf 'microg_persistent_pid: before=%s -> after=%s\\n' \"${gms_pers_before:-none}\" \"${gms_pers_after:-none}\"\n"
                + "printf 'broadcast_action: %s\\n' \"$bcast_action\"\n"
                + "printf 'broadcast_result: rc=%s %s\\n' \"$bcast_rc\" \"$(printf '%s' \"$bcast_out\" | tr '\\n' ' ')\"\n"
                + "exit $bcast_rc\n";
    }

    /** Executes the exact MacroDroid Shizuku wake sequence on demand and reports the result. */
    public static OpResult testMicroGWakeViaShizuku(Context context) {
        if (context == null) return new OpResult(false, "Context unavailable");
        Context ctx = appOrSelf(context);
        if (!ShizukuBridge.isRunning(ctx)) {
            return new OpResult(false, "Shizuku is not running. Start Shizuku first.");
        }
        if (!ShizukuBridge.isAuthorized(ctx)) {
            return new OpResult(false, "Shizuku is not authorized. Grant permission first.");
        }

        String selfPkg = sanitizePackage(ctx.getPackageName());
        String gmsPkg = sanitizePackage(PatchSettings.getGmsPackage(ctx));
        String cmd = buildTestWakeCommand(selfPkg, gmsPkg);
        ShizukuBridge.ExecResult res = ShizukuBridge.exec(ctx, new String[]{"sh", "-c", cmd}, CMD_TIMEOUT_MS);
        String out = res.output == null ? "" : res.output.trim();
        boolean ok = res.exitCode == 0;
        String actionUsed = out.contains(FALLBACK_RECONNECT_ACTION)
                ? FALLBACK_RECONNECT_ACTION
                : gmsReconnectAction(gmsPkg);
        record(ctx, "Test MicroG Wake " + (ok ? "ok" : ("exit " + res.exitCode)) + " (" + actionUsed + ")");
        return new OpResult(ok, out.isEmpty() ? ("Exit code " + res.exitCode) : out);
    }

    // endregion

    // region Diagnostics snapshot.

    static String buildDiagnosticsShellCommand(String selfPkg, String gmsPkg, String stockPkg, boolean xiaomi) {
        StringBuilder sb = new StringBuilder();
        sb.append("u0() { l=$(dumpsys -t 5 package \"$1\" 2>/dev/null | grep 'User 0:.*stopped=' | head -n 1); ");
        sb.append("[ -z \"$l\" ] && l=$(dumpsys package \"$1\" 2>/dev/null | grep 'User 0:.*stopped=' | head -n 1); ");
        sb.append("echo \"${l:-unavailable}\"; }\n");
        sb.append("echo \"=== Patched Voice (").append(selfPkg).append(") ===\"\n");
        sb.append("echo \"pid=$(pidof '").append(selfPkg).append("' 2>/dev/null || echo none)\"\n");
        sb.append("echo \"state=$(u0 '").append(selfPkg).append("')\"\n");
        if (!gmsPkg.isEmpty()) {
            sb.append("echo \"=== Morphe MicroG 8 (").append(gmsPkg).append(") ===\"\n");
            sb.append("echo \"pid=$(pidof '").append(gmsPkg).append("' 2>/dev/null || echo none) persistent_pid=$(pidof '").append(gmsPkg).append(":persistent' 2>/dev/null || echo none)\"\n");
            sb.append("echo \"state=$(u0 '").append(gmsPkg).append("')\"\n");
        }
        sb.append("echo \"=== Stock Google Voice (").append(stockPkg).append(") ===\"\n");
        sb.append("if pm path '").append(stockPkg).append("' >/dev/null 2>&1; then\n");
        sb.append("  echo \"installed=true pid=$(pidof '").append(stockPkg).append("' 2>/dev/null || echo none)\"\n");
        sb.append("  echo \"state=$(u0 '").append(stockPkg).append("')\"\n");
        sb.append("else\n");
        sb.append("  echo 'installed=false'\n");
        sb.append("fi\n");
        if (xiaomi) {
            sb.append("echo '=== HyperOS Settings ==='\n");
            sb.append("echo \"MILLET_NO_RESTRICT_APP=$(settings get system ").append(KEY_MILLET).append(" 2>/dev/null)\"\n");
            sb.append("echo \"com.miui.game.allowlist=$(settings get system ").append(KEY_GAME_ALLOWLIST).append(" 2>/dev/null)\"\n");
            sb.append("echo \"aurogon_enable=$(settings get global ").append(KEY_AUROGON_ENABLE).append(" 2>/dev/null)\"\n");
        }
        sb.append("echo '=== Recent Relay Debug Logs ==='\n");
        sb.append("logs=$(ls -1t /sdcard/Download/morphe-voice-relay-logcat-* '/sdcard/Android/data/")
                .append(selfPkg).append("/files/Download/'morphe-voice-relay-logcat-* 2>/dev/null | head -n 10)\n");
        sb.append("if [ -n \"$logs\" ]; then printf '%s\\n' \"$logs\"; else echo '(none found)'; fi\n");
        return sb.toString();
    }

    /**
     * Builds a clean, copyable diagnostics snapshot (device/SDK, GSF android_id, permissions/AppOps,
     * package states, and HyperOS lists when applicable). MUST be called from a background thread.
     */
    public static String readDiagnosticsSnapshot(Context context) {
        if (context == null) return "Context unavailable.";
        Context ctx = appOrSelf(context);
        String selfPkg = sanitizePackage(ctx.getPackageName());
        String gmsPkg = sanitizePackage(PatchSettings.getGmsPackage(ctx));
        String stockPkg = sanitizePackage(STOCK_VOICE_PKG);
        boolean xiaomi = PatchSettings.isXiaomiDevice();

        String selfVer = getAppVersionName(ctx, selfPkg);
        String gmsVer = getAppVersionName(ctx, gmsPkg);
        boolean gmsReachable = gmsVer != null && isMicroGReachable(ctx);
        String stockVer = getAppVersionName(ctx, stockPkg);
        boolean stockEnabled = stockVer != null && isPackageEnabled(ctx, stockPkg);
        PermissionAudit audit = auditPermissions(ctx);

        StringBuilder out = new StringBuilder();
        out.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | Android ").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        out.append("Self: ").append(selfPkg).append(selfVer != null ? (" v" + selfVer) : "").append('\n');
        out.append("MicroG 8: ").append(gmsPkg).append(' ')
                .append(gmsVer != null ? ("v" + gmsVer + " (reachable=" + gmsReachable + ")") : "not_installed")
                .append('\n');
        out.append("Stock Voice: ").append(stockPkg).append(' ')
                .append(stockVer != null ? ("v" + stockVer + " (enabled=" + stockEnabled + ")") : "not_installed")
                .append('\n');
        out.append("Doze/FSI (self): ignoreBatteryOpt=").append(isSelfIgnoringBatteryOptimizations(ctx))
                .append(", canUseFSI=").append(canUseFullScreenIntent(ctx)).append('\n');
        out.append("GSF android_id: ").append(getGsfAndroidIdStatus()).append('\n');
        out.append("Permissions: missingCore=")
                .append(audit.missingCallCore.isEmpty() ? "none" : joinStrings(shortPermNames(audit.missingCallCore), ","))
                .append(", missingOptional=")
                .append(audit.missingRuntime.isEmpty() ? "none" : joinStrings(shortPermNames(audit.missingRuntime), ","))
                .append(", phoneGroup=").append(audit.phoneGroupGranted).append('/').append(audit.phoneGroupTotal)
                .append(", micAppOp=").append(audit.recordAudioAppOp)
                .append(", restrictedOps=")
                .append(audit.restrictedAppOps.isEmpty() ? "none" : joinStrings(audit.restrictedAppOps, ","))
                .append('\n');

        boolean shizukuRun = ShizukuBridge.isRunning(ctx);
        boolean shizukuAuth = shizukuRun && ShizukuBridge.isAuthorized(ctx);
        out.append("Shizuku: running=").append(shizukuRun).append(", authorized=").append(shizukuAuth).append('\n');

        if (shizukuAuth) {
            boolean gmsDoze = gmsVer != null && isPackageInDozeWhitelistViaShizuku(ctx, gmsPkg);
            out.append("MicroG 8 Doze whitelist: ").append(gmsDoze).append('\n');
            if (xiaomi) {
                HyperOsStatus hos = getHyperOsStatus(ctx);
                out.append("HyperOS: millet=").append(hos.milletOk)
                        .append(", aurogon=").append(hos.aurogonOk)
                        .append(", gameAllowlist=").append(hos.gameAllowlistOk).append('\n');
            }
            String cmd = buildDiagnosticsShellCommand(selfPkg, gmsPkg, stockPkg, xiaomi);
            ShizukuBridge.ExecResult res = ShizukuBridge.exec(ctx, new String[]{"sh", "-c", cmd}, 6_000L);
            String shellOut = res.output == null ? "" : res.output.trim();
            if (!shellOut.isEmpty()) {
                out.append('\n').append(shellOut).append('\n');
            } else {
                out.append("\n(No Shizuku package snapshot output, exit ").append(res.exitCode).append(")\n");
            }
        } else {
            out.append("\n(Start & authorize Shizuku for live PID, stopped= state, and HyperOS list snapshot.)\n");
        }
        return out.toString().trim();
    }

    // endregion

    // region Shared utilities.

    private static Context appOrSelf(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static void record(Context context, String msg) {
        Log.w(TAG, msg);
        if (context != null) {
            PatchSettings.recordRelayStatus(context, msg);
        }
    }

    static String sanitizePackage(String pkg) {
        if (pkg == null) return "";
        StringBuilder sb = new StringBuilder(pkg.length());
        for (int i = 0; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String sanitizePermission(String perm) {
        return sanitizePackage(perm);
    }

    static String sanitizeOpName(String op) {
        if (op == null) return "";
        StringBuilder sb = new StringBuilder(op.length());
        for (int i = 0; i < op.length(); i++) {
            char c = op.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == ':') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // endregion
}
