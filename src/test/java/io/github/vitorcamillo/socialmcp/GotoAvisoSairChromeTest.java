package io.github.vitorcamillo.socialmcp;

import static org.junit.jupiter.api.Assertions.*;

import io.github.selenium.javaDriverless.JavaDriverless;
import io.github.selenium.javaDriverless.types.By;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Pagina que pergunta "Sair do site?" nao pode prender o goto (TikTok Studio, 31/12/2026). */
class GotoAvisoSairChromeTest {

    @Test
    @Timeout(value = 50, unit = TimeUnit.SECONDS)
    void gotoSaiDaPaginaQuePergunta(@TempDir Path tmp) throws Exception {
        Store store = new Store(tmp.resolve("home"));
        try (ChromeFalso cf = ChromeFalso.abrir(tmp, store)) {
            cf.pagina("/presa", "<html><body><button id='b'>toque</button><script>"
                    + "addEventListener('beforeunload', e => { e.preventDefault(); e.returnValue = 'x'; });"
                    + "</script></body></html>");
            cf.pagina("/lista", "<html><body>lista carregada</body></html>");
            BrowserPool pool = new BrowserPool(store);
            try {
                JavaDriverless d = pool.get(ChromeFalso.REDE);
                d.get("https://bsky.app/presa");
                // O Chrome so pergunta depois de um gesto real na pagina.
                RealClick.click(d.findElement(By.cssSelector("#b")), "mouse", new Random(1));
                long t0 = System.nanoTime();
                int tentativas = Tools.navegar(d, "https://bsky.app/lista", Thread::sleep);
                long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                System.out.println("NAVEGOU em " + ms + " ms, tentativas " + tentativas);
                assertEquals("https://bsky.app/lista", d.getCurrentUrl());
                assertTrue(String.valueOf(d.executeScript("return document.body.innerText")).contains("lista carregada"));
                assertTrue(ms < 30_000, "goto preso por " + ms + " ms");
            } finally {
                pool.closeAll();
            }
        }
    }
}
