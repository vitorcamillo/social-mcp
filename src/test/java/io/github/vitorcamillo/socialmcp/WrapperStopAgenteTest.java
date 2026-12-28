package io.github.vitorcamillo.socialmcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** bin/social-mcp: com SOCIAL_MCP_AGENTE=1 o STOP geral e recusado; sem a marca, chega a CLI. */
class WrapperStopAgenteTest {
    @TempDir Path tmp;

    private String rodar(String agente, int esperado, String... cli) throws Exception {
        // copia do wrapper com jar e java falsos: nada toca o home real nem o MCP
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path script = Files.write(bin.resolve("social-mcp"), Files.readAllBytes(Path.of("bin/social-mcp")));
        Files.createDirectories(tmp.resolve("target"));
        Files.writeString(tmp.resolve("target/social-mcp-0.1.0.jar"), "");
        Path falso = Files.writeString(Files.createDirectories(tmp.resolve("falso")).resolve("java"),
                "#!/bin/sh\necho \"JAVA $*\"\n");
        assertTrue(falso.toFile().setExecutable(true));
        var cmd = new java.util.ArrayList<>(java.util.List.of("bash", script.toString(), "--cli"));
        cmd.addAll(java.util.List.of(cli));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("PATH", tmp.resolve("falso") + ":" + System.getenv("PATH"));
        pb.environment().put("SOCIAL_MCP_HOME", tmp.resolve("home").toString());
        pb.environment().remove("SOCIAL_MCP_AGENTE");
        if (agente != null) pb.environment().put("SOCIAL_MCP_AGENTE", agente);
        Process p = pb.start();
        String saida = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(20, TimeUnit.SECONDS));
        assertEquals(esperado, p.exitValue(), saida);
        return saida;
    }

    @Test void agenteNaoLigaNemDesligaOStop() throws Exception {
        assertTrue(rodar("1", 2, "stop", "on").contains("so pode ser ligado"));
        rodar("1", 2, "stop", "off");
    }

    @Test void agenteSegueUsandoOResto() throws Exception {
        assertTrue(rodar("1", 0, "status").contains("--cli status"));
    }

    @Test void donoContinuaPodendo() throws Exception {
        assertTrue(rodar(null, 0, "stop", "on").contains("--cli stop on"));
    }
}
