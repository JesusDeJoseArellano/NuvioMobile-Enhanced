package app.losslesscaster.tv;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Installs a newer version of this app sent by the paired PC. Android itself asks the person to
 * confirm, and refuses anything not signed with the same key as the installed app.
 */
final class Updater {
    static final String ACTION = "app.losslesscaster.tv.INSTALL_STATUS";
    private static final int FLAG_MUTABLE = 1 << 25; // PendingIntent.FLAG_MUTABLE, API 31

    private Updater() {}

    static void install(Activity a, LinkServer link, String key, String sha256)
            throws IOException, NoSuchAlgorithmException {
        PackageInstaller installer = a.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(a.getPackageName());
        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        boolean committed = false;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (LinkServer.Pipe pipe = link.open(key, 0);
                    OutputStream out = session.openWrite("app", 0, pipe.size)) {
                byte[] buf = new byte[65536];
                long left = pipe.size;
                for (int n; left > 0 && (n = pipe.in.read(buf)) > 0; left -= n) {
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                }
                if (left != 0) throw new IOException("The update didn't arrive completely");
                session.fsync(out);
            }
            StringBuilder got = new StringBuilder();
            for (byte b : digest.digest()) got.append(String.format("%02x", b));
            if (!got.toString().equals(sha256)) throw new IOException("The update arrived damaged");
            Intent back = new Intent(a, MainActivity.class).setAction(ACTION);
            session.commit(PendingIntent.getActivity(a, id, back,
                    PendingIntent.FLAG_UPDATE_CURRENT | FLAG_MUTABLE).getIntentSender());
            committed = true;
        } finally {
            if (!committed) session.abandon();
            session.close();
        }
    }
}
