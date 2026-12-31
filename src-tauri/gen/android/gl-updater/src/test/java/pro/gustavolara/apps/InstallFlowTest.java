package pro.gustavolara.apps;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.pm.PackageInstaller;
import org.junit.Test;

public class InstallFlowTest {
    private static final long NOW = 1_000_000_000L;

    @Test
    public void retomaOQueFoiAceitoDepoisQueAPermissaoEDada() {
        assertTrue(AppUpdater.resumesAccepted(7, NOW - 5_000, 7, NOW, true));
    }

    @Test
    public void naoRetomaSemPermissaoOutraVersaoOuVencido() {
        assertFalse(AppUpdater.resumesAccepted(7, NOW - 5_000, 7, NOW, false));
        assertFalse(AppUpdater.resumesAccepted(6, NOW - 5_000, 7, NOW, true));
        assertFalse(AppUpdater.resumesAccepted(-1, 0, 7, NOW, true));
        assertFalse(AppUpdater.resumesAccepted(7, NOW - AppUpdater.ACCEPTED_MS, 7, NOW, true));
        assertFalse(AppUpdater.resumesAccepted(7, NOW + 60_000, 7, NOW, true)); // relógio do aparelho mudou
    }

    @Test
    public void distingueBloqueioDoPlayProtectDeCancelamento() {
        int aborted = PackageInstaller.STATUS_FAILURE_ABORTED;
        assertTrue(AppUpdater.blockedByProtect(aborted, "INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed"));
        assertTrue(AppUpdater.blockedByProtect(PackageInstaller.STATUS_FAILURE_BLOCKED, null));
        assertFalse(AppUpdater.blockedByProtect(aborted, "INSTALL_FAILED_ABORTED: User rejected permissions"));
        assertFalse(AppUpdater.blockedByProtect(PackageInstaller.STATUS_FAILURE_STORAGE, null));
    }
}
