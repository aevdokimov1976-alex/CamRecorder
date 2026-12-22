package dev.vakdeveloper.camrecorder;

final class UpdatePolicy {
    // All betas between stable releases share the last stable versionCode.
    // The user can switch back without requesting a package downgrade.
    static boolean accepts(long installedCode, String installed, long code, String name, boolean beta) {
        if (code < installedCode || (!beta && name.contains("-beta."))) return false;
        if (code > installedCode) return true;
        if (installed.equals(name)) return false;
        if (!name.contains("-beta.")) return installed.contains("-beta.");
        if (!installed.contains("-beta.")) return true;
        String prefix = name.substring(0, name.lastIndexOf('.') + 1);
        if (!installed.startsWith(prefix)) return false;
        return new java.math.BigInteger(name.substring(prefix.length())).compareTo(
                new java.math.BigInteger(installed.substring(prefix.length()))) > 0;
    }
}
