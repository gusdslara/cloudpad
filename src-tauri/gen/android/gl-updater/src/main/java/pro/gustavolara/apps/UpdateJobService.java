package pro.gustavolara.apps;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Verificação periódica (~1 h) em segundo plano: avisos do feed e aviso de versão nova (sem baixar). */
public final class UpdateJobService extends JobService {
    @Override public boolean onStartJob(final JobParameters params) {
        if (!AppUpdater.isEnabled(this)) return false;
        new Thread(() -> {
            try {
                AppUpdater.runCheck(getApplicationContext(), AppUpdater.MODE_BACKGROUND); // só avisa; não baixa sem o "sim"
            } finally {
                jobFinished(params, false);
            }
        }, "gl-updater-job").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return true;
    }
}
