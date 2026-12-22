package io.github.vitorcamillo.socialmcp;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Testes que matam mutantes das validacoes, do jaNoEstado depois de passo publico,
 * do extract com vazio/vazioProva e dos links quebrados no texto.
 */
class ToolsReceitasMutantesTest {

    @TempDir
    static Path tmp;

    private static Store store;
    private static ChromeFalso chrome;
    private static Tools tools;
    private static int seq;

    // ---------- fixture ----------

    @BeforeAll
    static void abrirFixture() throws Exception {
        store = new Store(tmp.resolve("home"));
        chrome = ChromeFalso.abrir(tmp, store);
        configurarRapido();
        publicarPaginas();
        tools = new Tools(store);
    }

    @AfterAll
    static void fecharFixture() {
        if (tools != null) tools.shutdown();
        if (chrome != null) chrome.close();
    }

    private TypeText.Pausa pausaOriginal;
    private List<Long> pausas;

    @BeforeEach
    void trocarPausaPorGravador() {
        pausaOriginal = Tools.pausa;
        pausas = Collections.synchronizedList(new ArrayList<>());
        Tools.pausa = ms -> pausas.add(ms);
    }

    @AfterEach
    void restaurarPausa() {
        Tools.pausa = pausaOriginal;
    }

    private static void configurarRapido() throws Exception {
        Path cfg = store.configPath();
        ObjectNode raiz = (ObjectNode) Json.parse(Files.readString(cfg, StandardCharsets.UTF_8));
        ObjectNode d = (ObjectNode) raiz.path("defaults");
        d.put("maxBatchesPerDay", 500);
        d.put("maxPublicActionsPerDay", 500);
        d.put("maxPublicStepsPerBatch", 50);
        d.put("minMinutesBetweenPublicActions", 0);
        d.set("stepDelayMs", Json.parse("[1,1]"));
        d.set("typeChunkDelayMs", Json.parse("[1,1]"));
        d.put("closeAfterBatch", false);
        d.put("travaIncertezaDesde", "2999-01-01");
        Files.writeString(cfg, Json.writePretty(raiz), StandardCharsets.UTF_8);
    }

    private static void publicarPaginas() {
        chrome.pagina("/depois",
                "<html><body><header><button onclick=\"this.innerText='Seguindo'\">Seguir</button></header></body></html>");
        chrome.pagina("/outro",
                "<html><body><header><button>Bloqueado</button></header></body></html>");
        chrome.pagina("/tardia", """
                <html><body>
                <div id="t"></div><i id="p"></i>
                <script>
                var n = 0;
                var el = document.getElementById('t');
                Object.defineProperty(el, 'innerText', {configurable: true,
                  get: function() { return n++ === 0 ? '' : 'conversa tardia'; }});
                </script>
                </body></html>
                """);
        chrome.pagina("/vazia", "<html><body><div id=\"v\"></div></body></html>");
        chrome.pagina("/quebra",
                "<html><body><p><a href=\"https://reservaja.uk/\">Fale<br>conosco</a></p></body></html>");
        chrome.pagina("/shadow", """
                <html><body>
                <div id="h"></div>
                <script>
                var h = document.getElementById('h');
                var root = h.attachShadow({mode: 'open'});
                root.innerHTML = '<style>.invisible{font-size:0;line-height:0;display:inline-block;width:0;height:0;position:absolute}</style>'
                  + '<p>Veja <a href="https://reservaja.uk/eventos/fever/shakira-las-881295">'
                  + '<span class="invisible">https://</span><span class="ellipsis">reservaja.uk/eventos/fever/sha</span>'
                  + '<span class="invisible">kira-las-881295</span></a> hoje</p>';
                </script>
                </body></html>
                """);
    }

    // ---------- helpers de lote ----------

    private static ObjectNode acao(String kind) {
        return Json.obj().put("network", "bluesky").put("kind", kind).put("description", "teste");
    }

    private static ObjectNode irPara(String caminho) {
        return acao("goto").put("url", "https://bsky.app" + caminho);
    }

    private static JsonNode executar(JsonNode acoes) throws Exception {
        BatchStore bs = new BatchStore(store);
        String id = bs.draft("teste receitas mutantes " + (seq++), acoes).path("id").asText();
        bs.approve(id, "humano", "teste local", List.of(), true, true);
        return Json.parse(tools.call("social_execute_batch", Json.obj().put("batchId", id)));
    }

    // ---------- 1. validacoes ----------

    @Test
    void validacoesRecusamCombinacoesErradas() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/perfil"));
        acoes.add(acao("click").put("selector", "css:button").put("jaFeito", "Seguindo"));
        IllegalArgumentException erroDraft = assertThrows(IllegalArgumentException.class,
                () -> new BatchStore(store).draft("x", acoes));
        assertNotNull(erroDraft.getMessage());
        assertTrue(erroDraft.getMessage().contains("jaFeito so vale em verify_text"),
                erroDraft.getMessage());

        JsonNode semSelector = Json.obj().put("kind", "extract").put("what", "text")
                .put("vazio", "(x)").put("vazioProva", "css:i");
        IllegalArgumentException erroSemSelector = assertThrows(IllegalArgumentException.class,
                () -> BatchStore.validateExtract(semSelector, 0));
        assertNotNull(erroSemSelector.getMessage());
        assertTrue(erroSemSelector.getMessage().contains("extract vazio exige"),
                erroSemSelector.getMessage());

        JsonNode vazioNumerico = Json.obj().put("kind", "extract").put("what", "text")
                .put("selector", "css:#l").put("vazio", 7).put("vazioProva", "css:i");
        IllegalArgumentException erroNumerico = assertThrows(IllegalArgumentException.class,
                () -> BatchStore.validateExtract(vazioNumerico, 0));
        assertNotNull(erroNumerico.getMessage());
        assertTrue(erroNumerico.getMessage().contains("extract vazio exige"),
                erroNumerico.getMessage());

        JsonNode vazioEmBranco = Json.obj().put("kind", "extract").put("what", "text")
                .put("selector", "css:#l").put("vazio", "  ").put("vazioProva", "css:i");
        IllegalArgumentException erroBranco = assertThrows(IllegalArgumentException.class,
                () -> BatchStore.validateExtract(vazioEmBranco, 0));
        assertNotNull(erroBranco.getMessage());
        assertTrue(erroBranco.getMessage().contains("extract vazio exige"),
                erroBranco.getMessage());
    }

    // ---------- 2. jaNoEstado depois de passo publico ----------

    @Test
    @Timeout(60)
    void jaNoEstadoDepoisDePassoPublicoEFalha() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/depois"));
        acoes.add(acao("click").put("selector", "css:header button"));
        acoes.add(acao("verify_text").put("selector", "css:header button")
                .put("expect", "Pronto").put("jaFeito", "Seguindo"));

        JsonNode resumo = executar(acoes);
        assertTrue(resumo.path("abortado").asBoolean(false), resumo.toString());
        assertFalse(resumo.path("jaNoEstado").asBoolean(false), resumo.toString());
        assertTrue(resumo.path("motivo").asText("").contains("falhou"), resumo.toString());
    }

    // ---------- 3. outro texto nao e jaNoEstado ----------

    @Test
    @Timeout(60)
    void outroTextoNaoEJaNoEstado() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/outro"));
        acoes.add(acao("verify_text").put("selector", "css:header button")
                .put("expect", "Seguir").put("jaFeito", "Seguindo"));
        acoes.add(acao("click").put("selector", "css:header button"));

        JsonNode resumo = executar(acoes);
        assertTrue(resumo.path("abortado").asBoolean(false), resumo.toString());
        assertFalse(resumo.path("jaNoEstado").asBoolean(false), resumo.toString());
        assertTrue(resumo.path("motivo").asText("").contains("falhou"), resumo.toString());
    }

    // ---------- 4. lista que chega durante a prova nao e vazia ----------

    @Test
    @Timeout(60)
    void listaQueChegaDuranteAProvaNaoEVazia() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/tardia"));
        acoes.add(acao("extract").put("what", "text").put("selector", "css:#t")
                .put("vazio", "(sem conversas)").put("vazioProva", "css:#p"));

        JsonNode resumo = executar(acoes);
        assertFalse(resumo.path("abortado").asBoolean(false), resumo.toString());
        JsonNode extraido = resumo.path("passos").get(1).path("extraido");
        assertTrue(extraido.isArray(), resumo.toString());
        assertEquals(1, extraido.size(), resumo.toString());
        assertEquals("conversa tardia", extraido.get(0).asText(), resumo.toString());
    }

    // ---------- 5. extract sem vazio devolve lista vazia ----------

    @Test
    @Timeout(60)
    void extractSemVazioDevolveListaVazia() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/vazia"));
        acoes.add(acao("extract").put("what", "text").put("selector", "css:#v"));

        JsonNode resumo = executar(acoes);
        assertFalse(resumo.path("abortado").asBoolean(false), resumo.toString());
        JsonNode extraido = resumo.path("passos").get(1).path("extraido");
        assertTrue(extraido.isArray(), resumo.toString());
        assertEquals(0, extraido.size(), resumo.toString());
    }

    // ---------- 6. link com quebra que nao e url fica como esta ----------

    @Test
    @Timeout(60)
    void linkComQuebraQueNaoEUrlFicaComoEsta() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/quebra"));
        acoes.add(acao("extract").put("what", "text"));

        JsonNode resumo = executar(acoes);
        assertFalse(resumo.path("abortado").asBoolean(false), resumo.toString());
        JsonNode extraido = resumo.path("passos").get(1).path("extraido");
        assertTrue(extraido.isArray(), resumo.toString());
        boolean achouFale = false;
        boolean contemFaleconosco = false;
        for (JsonNode linha : extraido) {
            String texto = linha.asText();
            if ("Fale".equals(texto)) achouFale = true;
            if (texto.contains("Faleconosco")) contemFaleconosco = true;
        }
        assertTrue(achouFale, resumo.toString());
        assertFalse(contemFaleconosco, resumo.toString());
    }

    // ---------- 7. link quebrado dentro de shadow DOM ----------

    @Test
    @Timeout(60)
    void linkQuebradoDentroDeShadowSaiInteiro() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/shadow"));
        acoes.add(acao("extract").put("what", "text").put("match", "reservaja.uk"));

        JsonNode resumo = executar(acoes);
        assertFalse(resumo.path("abortado").asBoolean(false), resumo.toString());
        JsonNode extraido = resumo.path("passos").get(1).path("extraido");
        assertTrue(extraido.isArray(), resumo.toString());
        boolean achou = false;
        for (JsonNode linha : extraido) {
            if (linha.asText().contains("https://reservaja.uk/eventos/fever/shakira-las-881295")) {
                achou = true;
                break;
            }
        }
        assertTrue(achou, resumo.toString());
    }
}
