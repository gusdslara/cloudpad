package pro.gustavolara.apps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.Map;
import org.junit.Test;

public class HeadersProviderTest {
    private static final String BASE = "https://apps.gustavolara.pro";
    private static final AppUpdater.HeadersProvider BEARER =
            (c, url) -> Collections.singletonMap("Authorization", "Bearer abc");

    @Test
    public void semProvedorNaoMandaNada() {
        assertTrue(AppUpdater.extraHeaders(null, null, BASE, BASE + "/v1/x/files/1/x.apk").isEmpty());
    }

    @Test
    public void mesmoHostRecebeOsCabecalhos() {
        Map<String, String> h = AppUpdater.extraHeaders(BEARER, null, BASE, BASE + "/v1/x/files/1/x.apk");
        assertEquals("Bearer abc", h.get("Authorization"));
    }

    @Test
    public void outroHostOuEsquemaNaoRecebe() {
        assertTrue(AppUpdater.extraHeaders(BEARER, null, BASE, "https://outro.example/x.apk").isEmpty());
        assertTrue(AppUpdater.extraHeaders(BEARER, null, BASE, "http://apps.gustavolara.pro/x.apk").isEmpty());
        assertTrue(AppUpdater.extraHeaders(BEARER, null, BASE, "https://apps.gustavolara.pro.evil.example/x").isEmpty());
        assertTrue(AppUpdater.extraHeaders(BEARER, null, BASE, "https://apps.gustavolara.pro:8443/x").isEmpty());
    }

    @Test
    public void provedorQueFalhaOuDevolveNullNaoQuebra() {
        AppUpdater.HeadersProvider nulo = (c, url) -> null;
        AppUpdater.HeadersProvider erro = (c, url) -> { throw new IllegalStateException("x"); };
        assertTrue(AppUpdater.extraHeaders(nulo, null, BASE, BASE + "/a").isEmpty());
        assertTrue(AppUpdater.extraHeaders(erro, null, BASE, BASE + "/a").isEmpty());
        assertTrue(AppUpdater.extraHeaders(BEARER, null, BASE, "não é url").isEmpty());
    }
}
