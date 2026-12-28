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
 * Testes das correcoes do social-mcp: retry de navegacao (Tools.navegar), verify_text
 * com jaFeito (lote e sonda), extract what=text com selector/vazio e link quebrado do
 * Mastodon no texto da pagina.
 */
class ToolsReceitasConsertoTest {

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
        Path dir = store.home.resolve("recipes");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("bluesky.json"), """
                {"network":"bluesky","actions":{
                  "follow_ui":{"params":[],"steps":[
                    {"kind":"goto","url":"https://bsky.app/perfil"},
                    {"kind":"verify_text","selector":"css:header button","expect":"Seguir","jaFeito":"Seguindo"},
                    {"kind":"click","selector":"css:header button","description":"seguir"}]}}}
                """, StandardCharsets.UTF_8);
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
        chrome.pagina("/perfil",
                "<html><body><header><h2>alvo</h2><button>Seguindo</button></header></body></html>");
        chrome.pagina("/inbox", """
                <html><body>
                <div id="lista"><i data-visualcompletion="css-img"></i></div>
                <input id="senha" type="password" value="valor-ficticio">
                <i id="oculta" style="display:none"></i>
                <div id="carregando"><div></div></div>
                <div id="cheia">conversa A<br>conversa B</div>
                </body></html>
                """);
        chrome.pagina("/toot", """
                <html><head><style>.invisible{font-size:0;line-height:0;display:inline-block;width:0;height:0;position:absolute}</style></head><body>
                <p>Antes https://<br>reservaja.uk/eventos/fever/sha<br>kira-las-881295 depois</p>
                <p>Veja <a href="https://reservaja.uk/eventos/fever/shakira-las-881295"><span class="invisible">https://</span><span class="ellipsis">reservaja.uk/eventos/fever/sha</span><span class="invisible">kira-las-881295</span></a> hoje</p>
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
        String id = bs.draft("teste receitas conserto " + (seq++), acoes).path("id").asText();
        bs.approve(id, "humano", "teste local", List.of(), true, true);
        return Json.parse(tools.call("social_execute_batch", Json.obj().put("batchId", id)));
    }

    /** A grade de fotos do Facebook nao mostra a legenda: ela so e lida na pagina da foto nova. */
    private static String conferenciaDaFoto(String destino, String seletor) throws Exception {
        return resultadoDaFoto(destino, seletor).path("conferencia").asText();
    }

    private static JsonNode resultadoDaFoto(String destino, String seletor) throws Exception {
        chrome.pagina("/grade", "<html><body><a data-id='1'></a><button id='b' onclick=\"var a=document.createElement('a');"
                + "a.setAttribute('data-id','22');document.body.prepend(a)\">Postar</button></body></html>");
        for (String p : List.of("/foto/22", "/foto/222", "/alheia")) {
            chrome.pagina(p, "<html><body><p id='inteira'>Show no sabado. Detalhes: https://reservaja.uk/.../sha... Ate la!</p>"
                    + "<p id='cortada'>Show no sabado. Ver mais</p></body></html>");
        }
        var acoes = Json.M.createArrayNode().add(irPara("/grade"));
        acoes.add(acao("capture_ids").put("name", "g").put("selector", "css:a").put("attr", "data-id").put("stableMs", 1000).put("waitMs", 2000));
        acoes.add(acao("click").put("selector", "css:#b"));
        acoes.add(acao("verify_new_id").put("name", "g").put("selector", "css:a").put("attr", "data-id").put("timeoutMs", 3000)
                .put("textoCompleto", "Show no sabado. Detalhes: https://reservaja.uk/eventos/fever/shakira-881295 Ate la!"));
        acoes.add(irPara(destino)).add(acao("verify_text").put("selector", seletor).put("expect", "Show no sabado."));
        return executar(acoes);
    }

    @Test
    @Timeout(120)
    void linkPartidoEmSpansConfereNoTextoDoElemento() throws Exception {
        String link = "<a href='https://reservaja.uk/alerta-de-preco?utm_source=mastodon&utm_medium=social'>"
                + "<span class='invisible'>https://</span><span class='ellipsis'>reservaja.uk/alerta-de-preco</span>"
                + "<span class='invisible'>?utm_source=mastodon&amp;utm_medium=social</span></a>";
        chrome.pagina("/toot-link", "<html><head><style>.invisible{font-size:0;line-height:0;display:inline-block;width:0;"
                + "height:0;position:absolute}</style></head><body><article id='t'><p>O vigia envia o Pix. " + link
                + "</p></article><div id='h'></div><script>document.getElementById('h').attachShadow({mode:'open'}).innerHTML="
                + "document.querySelector('style').outerHTML+document.getElementById('t').innerHTML</script></body></html>");
        String texto = "O vigia envia o Pix. https://reservaja.uk/alerta-de-preco?utm_source=mastodon&utm_medium=social";
        for (String seletor : List.of("css:#t", "css:#h")) {
            var acoes = Json.M.createArrayNode().add(irPara("/toot-link"));
            acoes.add(acao("verify_text").put("selector", seletor).put("expect", texto));
            JsonNode certo = executar(acoes);
            assertEquals(false, certo.path("abortado").asBoolean(), seletor + ": " + certo);
            acoes = Json.M.createArrayNode().add(irPara("/toot-link"));
            acoes.add(acao("verify_text").put("selector", seletor).put("expect", texto + "&outro=1"));
            assertEquals(true, executar(acoes).path("abortado").asBoolean(), "link diferente tem que falhar");
        }
    }

    @Test
    @Timeout(120)
    void legendaInteiraNaPaginaDoItemNovoDesfazADivergencia() throws Exception {
        assertEquals("fraca", conferenciaDaFoto("/foto/[[novo:g]]", "css:#cortada"), "legenda cortada nao prova");
        assertEquals("fraca", conferenciaDaFoto("/foto/[[novo:g]]", "css:body"), "pagina inteira nao prova");
        assertEquals("fraca", conferenciaDaFoto("/alheia", "css:#inteira"), "outra pagina nao prova");
        assertEquals("fraca", conferenciaDaFoto("/foto/2[[novo:g]]", "css:#inteira"), "id contido em outro nao prova");
        assertEquals("forte", conferenciaDaFoto("/foto/[[novo:g]]", "css:#inteira"));
    }

    @Test
    @Timeout(120)
    void seletorComIdProvadoNaoLeOutroPostDaMesmaPagina() throws Exception {
        String leNovo = "xpath://article[@id='post-[[novo:g]]']/p";
        for (String novo : List.of("Show no sabado.", "Outro texto")) {
            chrome.pagina("/perfil/22", "<html><body><article id='post-1'><p>Show no sabado.</p></article>"
                    + "<article id='post-22'><p>" + novo + "</p></article></body></html>");
            JsonNode r = resultadoDaFoto("/perfil/[[novo:g]]", leNovo);
            assertEquals(!novo.startsWith("Show"), r.path("abortado").asBoolean(), r.toString());
            if (r.path("abortado").asBoolean()) assertTrue(r.path("motivo").asText().contains("(texto: 'Outro texto'"), r.toString());
        }
    }

    @Test
    @Timeout(120)
    void textoDeOutroIdProvadoNaoCobreItemAberto() throws Exception {
        chrome.pagina("/dupla", "<html><body><a data-a='1' data-b='2'></a><button id='b' onclick=\""
                + "var a=document.createElement('a');a.dataset.a='22';a.dataset.b='33';document.body.prepend(a)\">Postar</button></body></html>");
        chrome.pagina("/dupla/22", "<html><body><p id='post-22'>Outro texto</p><p id='post-33'>Show no sabado.</p></body></html>");
        var acoes = Json.M.createArrayNode().add(irPara("/dupla"));
        for (String nome : List.of("a", "b")) {
            acoes.add(acao("capture_ids").put("name", nome).put("selector", "css:a").put("attr", "data-" + nome)
                    .put("stableMs", 1000).put("waitMs", 2000));
        }
        acoes.add(acao("click").put("selector", "css:#b"));
        acoes.add(acao("verify_new_id").put("name", "a").put("selector", "css:a").put("attr", "data-a")
                .put("textoCompleto", "Show no sabado."));
        acoes.add(acao("verify_new_id").put("name", "b").put("selector", "css:a").put("attr", "data-b"));
        acoes.add(irPara("/dupla/[[novo:a]]")).add(acao("verify_text").put("selector", "css:#post-[[novo:b]]").put("expect", "Show no sabado."));
        JsonNode r = executar(acoes);
        assertFalse(r.path("abortado").asBoolean(), r.toString());
        assertEquals("fraca", r.path("conferencia").asText(), r.toString());
    }

    @Test
    void semLeituraDaPaginaDoItemNovoNaoHaProva() throws Exception {
        var m = Tools.class.getDeclaredMethod("itemNovoMostra",
                io.github.selenium.javaDriverless.JavaDriverless.class, JsonNode.class, String.class, String.class);
        m.setAccessible(true);
        assertEquals(false, m.invoke(tools, null, acao("verify_text").put("selector", "css:#x"), "22", "texto"));
    }

    // ---------- 1. Tools.navegar ----------

    @Test
    void navegarRepeteUmaVezSoErroDeNavegacao() throws Exception {
        List<Long> gravadas = new ArrayList<>();
        int[] chamadas = {0};
        int retorno = Tools.navegar(() -> {
            chamadas[0]++;
            if (chamadas[0] == 1) throw new RuntimeException("Erro ao navegar para: x");
        }, ms -> gravadas.add(ms));
        assertEquals(2, retorno);
        assertEquals(List.of(2000L), gravadas);
        assertEquals(2, chamadas[0]);

        List<Long> semPausa = new ArrayList<>();
        int[] ok = {0};
        assertEquals(1, Tools.navegar(() -> ok[0]++, ms -> semPausa.add(ms)));
        assertEquals(List.of(), semPausa);
        assertEquals(1, ok[0]);

        List<Long> semPausaOutro = new ArrayList<>();
        int[] outro = {0};
        RuntimeException outroErro = assertThrows(RuntimeException.class, () -> Tools.navegar(() -> {
            outro[0]++;
            throw new RuntimeException("outro");
        }, ms -> semPausaOutro.add(ms)));
        assertEquals("outro", outroErro.getMessage());
        assertEquals(List.of(), semPausaOutro);
        assertEquals(1, outro[0]);

        List<Long> duas = new ArrayList<>();
        int[] sempre = {0};
        assertThrows(RuntimeException.class, () -> Tools.navegar(() -> {
            sempre[0]++;
            throw new RuntimeException("Erro ao navegar para: y");
        }, ms -> duas.add(ms)));
        assertEquals(2, sempre[0]);
        assertEquals(List.of(2000L), duas);
    }

    // ---------- 2. validacoes novas ----------

    @Test
    void validacoesNovas() {
        assertThrows(IllegalArgumentException.class, () -> BatchStore.validateVerifyText(
                Json.obj().put("kind", "verify_text").put("expect", "Seguir").put("jaFeito", "Seguindo"), 0));
        assertThrows(IllegalArgumentException.class, () -> BatchStore.validateVerifyText(
                Json.obj().put("kind", "verify_text").put("selector", "css:header button")
                        .put("expect", "Seguir").put("jaFeito", ""), 0));
        assertThrows(IllegalArgumentException.class, () -> BatchStore.validateVerifyText(
                Json.obj().put("kind", "verify_text").put("selector", "css:header button")
                        .put("expect", "Seguir").put("jaFeito", "Seguir de volta"), 0));

        assertThrows(IllegalArgumentException.class, () -> BatchStore.validateExtract(
                Json.obj().put("kind", "extract").put("what", "text").put("vazio", "(vazio)"), 0));
        assertThrows(IllegalArgumentException.class, () -> BatchStore.validateExtract(
                Json.obj().put("kind", "extract").put("what", "links").put("selector", "css:#lista"), 0));

        assertDoesNotThrow(() -> BatchStore.validateVerifyText(
                Json.obj().put("kind", "verify_text").put("selector", "css:header button")
                        .put("expect", "Seguir").put("jaFeito", "Seguindo"), 0));
        assertThrows(IllegalArgumentException.class, () -> BatchStore.validateExtract(
                Json.obj().put("kind", "extract").put("what", "text")
                        .put("selector", "css:#lista").put("vazio", "(vazio)"), 0));
        assertDoesNotThrow(() -> BatchStore.validateExtract(
                Json.obj().put("kind", "extract").put("what", "text").put("selector", "css:#lista")
                        .put("vazio", "(vazio)").put("vazioProva", "css:#lista i"), 0));
    }

    @Test
    @Timeout(60)
    void erroDeLeituraNaoConfirmaEstado() throws Exception {
        var acoes = Json.M.createArrayNode().add(irPara("/perfil"));
        acoes.add(acao("verify_text").put("selector", "css:#ausente")
                .put("expect", "Seguir").put("jaFeito", "indisponivel"));
        JsonNode resumo = executar(acoes);
        assertTrue(resumo.path("abortado").asBoolean());
        assertFalse(resumo.path("jaNoEstado").asBoolean());
        assertTrue(resumo.path("motivo").asText().contains("indisponivel"), resumo.toString());
    }

    @Test
    @Timeout(60)
    void extractBloqueiaSenha() throws Exception {
        var acoes = Json.M.createArrayNode().add(irPara("/inbox"));
        acoes.add(acao("extract").put("what", "text").put("selector", "css:#senha"));
        JsonNode resumo = executar(acoes);
        assertFalse(resumo.toString().contains("valor-ficticio"));
        assertTrue(resumo.path("abortado").asBoolean());
    }

    @Test
    @Timeout(60)
    void provaOcultaNaoConfirmaListaVazia() throws Exception {
        var acoes = Json.M.createArrayNode().add(irPara("/inbox"));
        acoes.add(acao("extract").put("what", "text").put("selector", "css:#carregando")
                .put("vazio", "(sem conversas)").put("vazioProva", "css:#oculta"));
        assertTrue(executar(acoes).path("motivo").asText().contains("sem a prova de lista vazia"));
    }

    // ---------- 3. lote com jaNoEstado ----------

    @Test
    @Timeout(60)
    void loteParaComJaNoEstadoSemClicar() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/perfil"));
        acoes.add(acao("verify_text").put("selector", "css:header button")
                .put("expect", "Seguir").put("jaFeito", "Seguindo"));
        acoes.add(acao("click").put("selector", "css:header button"));

        JsonNode resumo = executar(acoes);
        assertTrue(resumo.path("jaNoEstado").asBoolean(false), resumo.toString());
        assertTrue(resumo.path("abortado").asBoolean(false), resumo.toString());
        assertTrue(resumo.path("motivo").asText("").startsWith("ja no estado (nada a fazer) no passo "),
                resumo.toString());
        assertEquals("nenhum_passo_publico_feito", resumo.path("conferencia").asText(), resumo.toString());
        assertEquals(1, resumo.path("passosExecutados").asInt(-1), resumo.toString());
        assertEquals(2, resumo.path("passos").size(), resumo.toString());
        assertTrue(resumo.path("passos").get(1).path("jaNoEstado").asBoolean(false), resumo.toString());
    }

    // ---------- 4. sonda com jaNoEstado ----------

    @Test
    @Timeout(60)
    void sondaMostraJaNoEstado() throws Exception {
        store.setState("bluesky", "healthy", "teste", "teste");
        JsonNode out = Json.parse(tools.call("social_probe",
                Json.obj().put("network", "bluesky").put("action", "follow_ui")));
        assertTrue(out.path("ok").asBoolean(false), out.toString());
        assertTrue(out.path("jaNoEstado").asBoolean(false), out.toString());
        assertTrue(out.path("motivo").asText("")
                        .startsWith("receita viva ate a pre-condicao; alvo ja no estado: "),
                out.toString());
        assertTrue(out.path("primeiroControle").isNull(), out.toString());
    }

    // ---------- 5. extract com selector ----------

    @Test
    @Timeout(60)
    void extractComSelectorProvaListaVazia() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/inbox"));
        acoes.add(acao("extract").put("what", "text").put("selector", "css:#lista")
                .put("vazio", "(sem conversas)").put("vazioProva", "css:#lista i"));
        acoes.add(acao("extract").put("what", "text").put("selector", "css:#cheia"));
        JsonNode resumo = executar(acoes);
        assertFalse(resumo.path("abortado").asBoolean(false), resumo.toString());
        assertEquals(3, resumo.path("passos").size(), resumo.toString());

        JsonNode vazio = resumo.path("passos").get(1).path("extraido");
        assertTrue(vazio.isArray(), resumo.toString());
        assertEquals(1, vazio.size(), vazio.toString());
        assertEquals("(sem conversas)", vazio.get(0).asText());

        JsonNode cheia = resumo.path("passos").get(2).path("extraido");
        assertTrue(cheia.isArray(), resumo.toString());
        assertEquals(2, cheia.size(), cheia.toString());
        assertEquals("conversa A", cheia.get(0).asText());
        assertEquals("conversa B", cheia.get(1).asText());

        var ausente = Json.M.createArrayNode();
        ausente.add(irPara("/inbox"));
        ausente.add(acao("extract").put("what", "text").put("selector", "css:#naoexiste"));
        JsonNode falhou = executar(ausente);
        assertTrue(falhou.path("abortado").asBoolean(false), falhou.toString());
        assertTrue(falhou.path("motivo").asText("").contains("ausente"), falhou.toString());

        // container existe mas a lista ainda carrega (sem a prova de vazio): falha, nunca "sem conversas"
        var carregando = Json.M.createArrayNode();
        carregando.add(irPara("/inbox"));
        carregando.add(acao("extract").put("what", "text").put("selector", "css:#carregando")
                .put("vazio", "(sem conversas)").put("vazioProva", "css:#carregando i"));
        JsonNode semProva = executar(carregando);
        assertTrue(semProva.path("abortado").asBoolean(false), semProva.toString());
        assertTrue(semProva.path("motivo").asText("").contains("sem a prova de lista vazia"), semProva.toString());

        // match que filtra tudo nao e lista vazia
        var filtrada = Json.M.createArrayNode();
        filtrada.add(irPara("/inbox"));
        filtrada.add(acao("extract").put("what", "text").put("selector", "css:#cheia").put("match", "zzz")
                .put("vazio", "(sem conversas)").put("vazioProva", "css:#cheia"));
        JsonNode filtro = executar(filtrada);
        assertEquals(0, filtro.path("passos").get(1).path("extraido").size(), filtro.toString());
    }

    // ---------- 6. link quebrado do Mastodon no texto da pagina ----------

    @Test
    @Timeout(60)
    void linkDoMastodonSaiInteiroNoTexto() throws Exception {
        var acoes = Json.M.createArrayNode();
        acoes.add(irPara("/toot"));
        acoes.add(acao("extract").put("what", "text").put("match", "reservaja.uk"));
        acoes.add(acao("verify_text")
                .put("expect", "Veja https://reservaja.uk/eventos/fever/shakira-las-881295 hoje"));

        JsonNode resumo = executar(acoes);
        assertFalse(resumo.path("abortado").asBoolean(false), resumo.toString());
        JsonNode extraido = resumo.path("passos").get(1).path("extraido");
        assertTrue(extraido.isArray(), resumo.toString());
        assertEquals("reservaja.uk/eventos/fever/sha", extraido.path(0).asText(), extraido.toString());
        boolean achou = false;
        for (JsonNode linha : extraido) {
            if (linha.asText().contains("https://reservaja.uk/eventos/fever/shakira-las-881295")) {
                achou = true;
                break;
            }
        }
        assertTrue(achou, extraido.toString());
    }
}
