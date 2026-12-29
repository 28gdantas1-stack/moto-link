package com.gabriel.motolink;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * A conexão com o painel e o log moram aqui, fora da tela. Assim, se o Android fechar ou recriar a
 * tela do app (o que às vezes acontece ao voltar para ele), a moto continua conectada e o log continua.
 */
final class Sessao implements Painel.Ouvinte {

    static final String VERSAO = Variante.VERSAO;

    interface Tela {
        void novaLinha(String linha);
        void novoEstado(String texto, boolean ok);
        void tudoDeNovo();
    }

    private static Sessao unica;

    static synchronized Sessao de(Context c) {
        if (unica == null) unica = new Sessao(c.getApplicationContext());
        return unica;
    }

    final Painel painel;
    final Rede rede;
    final Bolha bolha;
    final AndroidAuto aa;
    final Espera espera;
    private volatile boolean ativa;
    /** Por onde o painel desta conexão foi achado: bluetooth, wifi ou hotspot (null = ainda procurando). */
    private volatile String comoAchou;
    private long inicioConexao;

    /** O usuário mandou conectar e ainda não desconectou. */
    boolean ativa() { return ativa; }

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final StringBuilder logTudo = new StringBuilder();
    private final List<String> logTela = new ArrayList<>();
    private final SimpleDateFormat hora = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);
    private volatile Tela tela;
    private String estadoTexto = "Desconectado";
    private boolean estadoOk;
    private int freqPedida;

    private Sessao(Context app) {
        ctx = app;
        // o Hotspot já começa no modo compatível (foi o que funcionou); os outros só se o vídeo travar
        Video.software = app.getSharedPreferences("video", Context.MODE_PRIVATE).getBoolean("software", Variante.HOTSPOT);
        prepararCaixaPreta();
        painel = new Painel(app, this);
        rede = new Rede(app, this);
        bolha = new Bolha(app, this);
        aa = new AndroidAuto(app, rede.midia, new AndroidAuto.Avisos() {
            @Override public void log(String s) { Sessao.this.log(s); }
            @Override public void estado(String s, boolean ok) { Sessao.this.estado(s, ok); }
        });
        espera = new Espera(app, this);
        rede.aoComecarVideo = new Runnable() { @Override public void run() {
            Espera.lembrarTipo(ctx, comoAchou);        // da próxima vez, começa procurando por aqui
            if (!aa.ligado()) aa.conectar();          // painel pronto: tenta pôr o Android Auto nele
        }};
        log(Variante.NOME + " v" + VERSAO + " · Android " + Build.VERSION.RELEASE + " · " + Build.MODEL);
        contarFechamentoAnterior();
        if (Video.software) log("Vídeo: modo compatível (codificador por software).");
    }

    // ---------------------------------------------------------------- caixa-preta: por que o app fechou?
    /*
     * O log fica só na memória; se o app fecha sozinho, ele se perde. Então cada linha também vai para um arquivo,
     * e um erro não tratado é gravado antes do app morrer. Na próxima abertura, o log mostra o motivo do último
     * fechamento (o Android 11+ conta até travamentos nativos) e as últimas linhas da vez anterior.
     */
    private java.io.Writer arquivoLog;
    private String logAnterior;

    private void prepararCaixaPreta() {
        try {
            java.io.File atual = new java.io.File(ctx.getFilesDir(), "log-atual.txt");
            java.io.File anterior = new java.io.File(ctx.getFilesDir(), "log-anterior.txt");
            if (atual.exists()) {
                anterior.delete();
                atual.renameTo(anterior);
            }
            if (anterior.exists()) {
                byte[] b = new byte[(int) Math.min(anterior.length(), 64 * 1024)];
                java.io.RandomAccessFile f = new java.io.RandomAccessFile(anterior, "r");
                f.seek(Math.max(0, anterior.length() - b.length));
                f.readFully(b);
                f.close();
                logAnterior = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            }
            arquivoLog = new java.io.OutputStreamWriter(new java.io.FileOutputStream(atual), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
        final Thread.UncaughtExceptionHandler antes = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    log("✖ ERRO que fechou o app (thread " + t.getName() + "):\n" + sw);
                } catch (Throwable ignored) {}
                if (antes != null) antes.uncaughtException(t, e);
            }
        });
    }

    private void contarFechamentoAnterior() {
        String motivo = null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                List<android.app.ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 1);
                if (!l.isEmpty()) {
                    android.app.ApplicationExitInfo i = l.get(0);
                    motivo = motivoDeSaida(i.getReason()) + (i.getDescription() != null ? " (" + i.getDescription() + ")" : "")
                            + " em " + new SimpleDateFormat("dd/MM HH:mm:ss", Locale.ROOT).format(new Date(i.getTimestamp()));
                    int r = i.getReason();
                    boolean grave = r != 1 && r != 10 && r != 11 && r != 16;   // tudo, menos saída normal, usuário e atualização
                    if (!grave) { logAnterior = null; }
                }
            } catch (Exception ignored) {}
        }
        if (motivo != null) log("Último fechamento do app: " + motivo);
        if (Build.VERSION.SDK_INT >= 31) verErrosNativos(motivo != null && motivo.startsWith("ERRO nativo"));
        boolean teveErro = logAnterior != null && logAnterior.contains("✖ ERRO que fechou o app");
        if (logAnterior != null && (teveErro || motivo != null)) {
            String[] linhas = logAnterior.split("\n");
            int de = Math.max(0, linhas.length - (teveErro ? 120 : 40));
            StringBuilder sb = new StringBuilder();
            for (int i = de; i < linhas.length; i++) sb.append("   | ").append(linhas[i]).append('\n');
            log("★ Últimas linhas da vez anterior (antes de fechar):\n" + sb);
        }
        logAnterior = null;
    }

    /**
     * Erros nativos recentes: mostra o último (se foi o motivo do fechamento) e, se algum dos últimos fechamentos foi
     * o serviço de vídeo do celular morrendo, liga o modo de vídeo compatível sozinho.
     */
    private void verErrosNativos(boolean mostrarUltimo) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<android.app.ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 6);
            for (int k = 0; k < l.size(); k++) {
                android.app.ApplicationExitInfo i = l.get(k);
                if (i.getReason() != 5) continue;
                if (System.currentTimeMillis() - i.getTimestamp() > 3L * 24 * 3600 * 1000) break;
                boolean mostrar = mostrarUltimo && k == 0;
                if (!mostrar && Video.software) continue;
                if (detalharErroNativo(i, mostrar) && !Video.software) {
                    videoCompativel(true);
                    log("★ O serviço de vídeo deste celular travou. A partir de agora uso o modo de vídeo compatível (por software).");
                }
            }
        } catch (Throwable e) {
            log("  (não consegui ver os erros anteriores: " + e + ")");
        }
    }

    /** Lê o relatório (tombstone) de um erro nativo. Devolve true se foi o serviço de vídeo que morreu. */
    private boolean detalharErroNativo(android.app.ApplicationExitInfo ei, boolean mostrar) {
        try {
            java.io.InputStream in = ei.getTraceInputStream();
            if (in == null) { if (mostrar) log("  (o Android não guardou detalhes do erro nativo)"); return false; }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int r;
            while ((r = in.read(b)) > 0 && bo.size() < 400_000) bo.write(b, 0, r);
            in.close();
            byte[] d = bo.toByteArray();
            java.util.LinkedHashSet<String> partes = new java.util.LinkedHashSet<>();
            StringBuilder cur = new StringBuilder();
            for (int i = 0; i <= d.length; i++) {
                int c = i < d.length ? d[i] & 0xFF : 0;
                if (c >= 0x20 && c < 0x7F) { cur.append((char) c); continue; }
                if (cur.length() >= 6) {
                    String t = cur.toString().trim();
                    if (t.contains(".so") || t.contains("::") || t.contains("(") || t.contains("abort") || t.contains("Abort")
                            || t.contains("SIG") || t.contains("signal") || t.contains("Cause") || t.contains("video")
                            || t.contains("Thread") || t.contains("Codec") || t.contains("codec") || t.contains("aa-") || t.contains("Render"))
                        partes.add(t);
                }
                cur.setLength(0);
            }
            if (mostrar) {
                String resumo = Tombstone.resumo(d);
                if (resumo != null && !resumo.trim().isEmpty()) {
                    log("★ Detalhes do erro nativo:\n" + resumo);
                } else {
                    StringBuilder sb = new StringBuilder();
                    int n = 0;
                    for (String p : partes) { if (n++ >= 70) break; sb.append("   # ").append(p).append('\n'); }
                    log("★ Detalhes do erro nativo (" + d.length + " bytes):\n" + sb);
                }
            }
            boolean servicoDeVideo = false, morreu = false;
            for (String p : partes) {
                if (p.contains("DEAD_OBJECT")) morreu = true;
                if (p.contains("MediaCodec") || p.contains("stagefright") || p.contains("CodecLooper") || p.contains("bufferpool")) servicoDeVideo = true;
            }
            return morreu && servicoDeVideo;
        } catch (Throwable e) {
            if (mostrar) log("  (não consegui ler os detalhes do erro nativo: " + e + ")");
            return false;
        }
    }

    /** Liga/desliga o modo de vídeo compatível (vale a partir da próxima conexão). */
    void videoCompativel(boolean sim) {
        Video.software = sim;
        ctx.getSharedPreferences("video", Context.MODE_PRIVATE).edit().putBoolean("software", sim).apply();
    }

    private static String motivoDeSaida(int r) {
        switch (r) {
            case 1: return "o próprio app saiu";
            case 2: return "o sistema encerrou (sinal)";
            case 3: return "o sistema fechou por falta de memória";
            case 4: return "ERRO no app";
            case 5: return "ERRO nativo (do sistema ou do vídeo)";
            case 6: return "o app travou (ANR)";
            case 7: return "falha ao iniciar";
            case 8: return "permissão mudou";
            case 9: return "uso excessivo de recursos";
            case 10: return "o usuário pediu para fechar";
            case 11: return "o usuário parou o app";
            case 12: return "dependência fechou";
            case 14: return "congelado pelo sistema";
            case 15: return "pacote mudou";
            case 16: return "o app foi atualizado";
            default: return "outro motivo (" + r + ")";
        }
    }

    // ---------------------------------------------------------------- telas visíveis e bolinha
    private int telasVisiveis;

    /** Cada tela do app avisa quando aparece/some. Sem nenhuma tela visível, a bolinha segura o app vivo. */
    void telaVisivel(boolean sim) {
        telasVisiveis = Math.max(0, telasVisiveis + (sim ? 1 : -1));
        h.removeCallbacks(checarBolha);
        h.postDelayed(checarBolha, sim ? 0 : 350);           // espera a próxima tela abrir (troca entre telas)
    }

    private final Runnable checarBolha = new Runnable() {
        @Override public void run() {
            if (telasVisiveis > 0) { bolha.esconder(); return; }
            if ((ativa || rede.midia.transmitindo() || aa.ligado()) && Bolha.podeAparecer(ctx)) bolha.mostrar();
        }
    };

    // ---------------------------------------------------------------- tela
    void mostrarEm(Tela t) {
        tela = t;
        if (t != null) t.tudoDeNovo();
    }

    void soltar(Tela t) { if (tela == t) tela = null; }

    synchronized String linhasNaTela() {
        StringBuilder sb = new StringBuilder();
        for (String s : logTela) sb.append(s).append('\n');
        return sb.toString();
    }

    synchronized String logCompleto() { return logTudo.toString(); }

    synchronized void limparLog() {
        logTudo.setLength(0);
        logTela.clear();
    }

    String estadoTexto() { return estadoTexto; }
    boolean estadoOk() { return estadoOk; }

    // ---------------------------------------------------------------- ações
    void conectar() {
        espera.parar();
        ativa = true;
        comoAchou = null;
        inicioConexao = System.currentTimeMillis();
        Servico.ligar(ctx);
        situacaoDaBateria();
        vigiar();
        h.removeCallbacks(vigiaPainel);
        h.postDelayed(vigiaPainel, 20_000);
        if (Variante.TIPO == 0) {
            procurarEmTodos();
        } else if (Variante.NM) {
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES") != PackageManager.PERMISSION_GRANTED) {
                log("! Falta a permissão de dispositivos próximos (Wi-Fi). Abra o app e aceite.");
                estado("Falta a permissão de dispositivos próximos", false);
                return;
            }
            android.content.SharedPreferences q = ctx.getSharedPreferences("painel_nm", Context.MODE_PRIVATE);
            rede.entrarNoPainel(q.getString("nome", null), q.getString("mac", null));
        } else {
            painel.procurar();
        }
    }

    // ---------------------------------------------------------------- um app para todos os painéis
    /*
     * Os painéis Carbit da Zontes aparecem de três jeitos: pelo Bluetooth ("EC…", o celular cria o Wi-Fi Direct),
     * como aparelho Wi-Fi Direct ("ZT…", painéis com QR code) ou entrando no hotspot do celular. O app procura
     * pelos três ao mesmo tempo; quem achar primeiro ganha e as outras buscas param. Se já sabe qual é o desta
     * moto, começa por ele e só liga as outras buscas 20 s depois (assim não pega o painel da moto do lado).
     */
    private final Runnable buscaBluetooth = new Runnable() { @Override public void run() {
        if (ativa && comoAchou == null) painel.procurar();
    }};
    private final Runnable buscaWifi = new Runnable() { @Override public void run() {
        if (!ativa || comoAchou != null) return;
        android.content.SharedPreferences q = ctx.getSharedPreferences("painel_nm", Context.MODE_PRIVATE);
        rede.entrarNoPainel(q.getString("nome", null), q.getString("mac", null));
    }};

    /** O app já tem as permissões do Bluetooth para procurar o painel sozinho? */
    boolean podeProcurar() {
        if (Build.VERSION.SDK_INT >= 31)
            return ctx.checkSelfPermission("android.permission.BLUETOOTH_SCAN") == PackageManager.PERMISSION_GRANTED
                    && ctx.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED;
        return ctx.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == PackageManager.PERMISSION_GRANTED;
    }

    boolean temPermissaoWifi() {
        return Build.VERSION.SDK_INT < 33
                || ctx.checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES") == PackageManager.PERMISSION_GRANTED;
    }

    private void procurarEmTodos() {
        h.removeCallbacks(buscaBluetooth);
        h.removeCallbacks(buscaWifi);
        boolean wifiOk = temPermissaoWifi();
        String tipo = Espera.tipo(ctx);
        log("Procurando o painel pelo Bluetooth, Wi-Fi Direct e hotspot"
                + (tipo == null ? "" : " (primeiro pelo " + Espera.nomeTipo(tipo) + ", que funcionou da última vez)") + "…");
        if (!wifiOk) log("! Sem a permissão de dispositivos próximos: procuro só pelo Bluetooth.");
        if ("bluetooth".equals(tipo)) {
            h.post(buscaBluetooth);
            if (wifiOk) h.postDelayed(buscaWifi, 20_000);
        } else if (tipo != null && wifiOk) {
            h.post(buscaWifi);
            h.postDelayed(buscaBluetooth, 20_000);
        } else {
            h.post(buscaBluetooth);
            if (wifiOk) h.post(buscaWifi);
        }
    }

    @Override public void achouPeloBluetooth() {
        if (Variante.TIPO != 0) return;
        h.post(new Runnable() { @Override public void run() {
            if (comoAchou != null) return;
            comoAchou = "bluetooth";
            h.removeCallbacks(buscaWifi);
            rede.pararBuscaWifi();
        }});
    }

    @Override public void achouPeloWifi(final String como) {
        if (Variante.TIPO != 0) return;
        h.post(new Runnable() { @Override public void run() {
            if (comoAchou != null) return;
            comoAchou = como;
            h.removeCallbacks(buscaBluetooth);
            painel.pararDeProcurar();
            log("  (parei a busca pelo Bluetooth)");
        }});
    }

    /** A espera viu a moto ligar: avisa se falta o servidor do Android Auto e conecta. */
    void motoLigou(String como) {
        log("★ A moto ligou (vi o painel pelo " + como + "). Conectando sozinho…");
        Boolean servidor = AndroidAuto.servidorLigadoAgora();
        if (Boolean.FALSE.equals(servidor) && Lembrete.aaPreparado(ctx))
            Lembrete.servidorDesligado(ctx, "A moto ligou: falta o servidor do Android Auto",
                    "Toque aqui e depois em ⋮ → \"Iniciar servidor da unidade principal\". O Moto Link põe o Android Auto no painel sozinho.");
        conectar();
    }

    /**
     * Com a conexão automática: se o painel some por mais de 2 min e meio (moto desligada), encerra a conexão
     * e volta a esperar a moto, gastando pouco. Também tira o lembrete do servidor quando o AA aparece.
     */
    private final Runnable vigiaPainel = new Runnable() { @Override public void run() {
        if (!ativa) return;
        if (aa.temVideo()) Lembrete.tirarServidor(ctx);
        long ultimo = Math.max(inicioConexao, rede.ultimoSinal());
        if (Espera.ligada(ctx) && System.currentTimeMillis() - ultimo > 150_000) {
            log("O painel não aparece há mais de 2 minutos (moto desligada?). Volto a esperar a moto.");
            encerrar();
            espera.comecar(false);
            return;
        }
        h.postDelayed(this, 20_000);
    }};

    private void encerrar() {
        ativa = false;
        h.removeCallbacks(buscaBluetooth);
        h.removeCallbacks(buscaWifi);
        h.removeCallbacks(vigiaPainel);
        bolha.esconder();
        aa.parar();
        painel.desconectar();
        rede.parar();
    }

    /** Ligou ou desligou a conexão automática na tela. */
    void automatico(boolean ligada) {
        Espera.ligar(ctx, ligada);
        log("Conexão automática " + (ligada ? "ligada." : "desligada."));
        if (ligada) { if (!ativa) espera.comecar(false); }
        else { espera.parar(); if (!ativa) { Servico.desligar(ctx); estado("Desconectado", false); } }
    }

    // ---------------------------------------------------------------- QR code do painel (Moto Link NM)
    /** Lê o link do QR do painel (http://www.carbit.com.cn/...?name=ZT5Gf541&mac=...) e guarda nome e endereço. */
    String guardarQr(String link) {
        if (link == null) return null;
        link = link.trim();
        int q = link.indexOf('?');
        if (!link.contains("carbit.com.cn") || q < 0) return null;
        String nome = null, mac = null, bm = null;
        for (String par : link.substring(q + 1).split("&")) {
            int e = par.indexOf('=');
            if (e <= 0) continue;
            String k = par.substring(0, e), v;
            try { v = java.net.URLDecoder.decode(par.substring(e + 1), "UTF-8"); } catch (Exception x) { v = par.substring(e + 1); }
            if (k.equals("name")) nome = v;
            else if (k.equals("mac")) mac = v;
            else if (k.equals("bm")) bm = v;
        }
        if (nome == null && mac == null && bm != null && android.bluetooth.BluetoothAdapter.checkBluetoothAddress(bm.toUpperCase(Locale.ROOT))) {
            // QR dos painéis "EC…" (action=128): traz o endereço Bluetooth do painel
            ctx.getSharedPreferences("painel", Context.MODE_PRIVATE).edit().putString("mac", bm.toUpperCase(Locale.ROOT)).putBoolean("qr", true).apply();
            Espera.lembrarTipo(ctx, "bluetooth");
            log("QR do painel guardado: Bluetooth " + bm);
            return "Bluetooth " + bm;
        }
        if (nome == null && mac == null) return null;
        ctx.getSharedPreferences("painel_nm", Context.MODE_PRIVATE).edit().putString("nome", nome).putString("mac", mac).apply();
        log("QR do painel guardado: nome " + nome + ", endereço " + mac);
        return nome != null ? nome : mac;
    }

    /** Nome do painel guardado pelo QR (ou o último achado sozinho), para mostrar na tela. */
    String painelGuardado() {
        android.content.SharedPreferences q = ctx.getSharedPreferences("painel_nm", Context.MODE_PRIVATE);
        String n = q.getString("nome", null);
        if (n == null) n = q.getString("ultimoNome", null);
        if (n == null) {
            String bt = ctx.getSharedPreferences("painel", Context.MODE_PRIVATE).getString("mac", null);
            if (bt != null) n = "Bluetooth " + bt;
        }
        return n;
    }

    boolean qrGuardado() {
        return ctx.getSharedPreferences("painel_nm", Context.MODE_PRIVATE).getString("nome", null) != null
                || ctx.getSharedPreferences("painel", Context.MODE_PRIVATE).getBoolean("qr", false);
    }

    /** Diz como o Android está tratando o app (economia de bateria, restrições, grupo de espera). */
    void situacaoDaBateria() {
        StringBuilder sb = new StringBuilder("Bateria: ");
        try {
            android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            boolean livre = pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            sb.append(livre ? "sem restrição ✓" : "OTIMIZADA (o Android pode congelar o app)");
        } catch (Exception e) { sb.append("?"); }
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT >= 28 && am.isBackgroundRestricted()) sb.append(" · RESTRITO em segundo plano");
        } catch (Exception ignored) {}
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                android.app.usage.UsageStatsManager u = (android.app.usage.UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
                sb.append(" · grupo ").append(u.getAppStandbyBucket());
            }
        } catch (Exception ignored) {}
        log(sb.toString());
    }

    boolean bateriaLivre() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Exception e) { return true; }
    }

    private Thread vigia;

    /** Uma linha que acorda a cada 100 ms: se ela demorar muito, foi o Android que congelou o app inteiro. */
    private synchronized void vigiar() {
        if (vigia != null) return;
        vigia = new Thread(new Runnable() { @Override public void run() {
            long antes = android.os.SystemClock.elapsedRealtime();
            int avisos = 0;
            while (true) {
                try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                long agora = android.os.SystemClock.elapsedRealtime();
                long d = agora - antes - 100;
                if (d > 400 && ativa && avisos++ < 60) log("  ⚠ o Android congelou o app inteiro por " + d + " ms");
                antes = agora;
            }
        }}, "vigia");
        vigia.setDaemon(true);
        vigia.start();
    }

    void desconectar() {
        boolean estava = ativa;
        encerrar();
        espera.parar();
        Servico.desligar(ctx);
        estado("Desconectado", false);
        log("Desconectado pelo botão.");
        if (estava && Espera.ligada(ctx)) espera.comecar(true);
    }

    /**
     * Botão Desligar: para tudo e o app sai do segundo plano. Desliga também a conexão automática, para ele
     * não voltar sozinho (nem depois de reiniciar o celular) até a pessoa ligar de novo.
     */
    void desligarTudo() {
        encerrar();
        espera.parar();
        Espera.ligar(ctx, false);
        Servico.desligar(ctx);
        bolha.esconder();
        estado("Desligado", false);
        log("Moto Link desligado pelo botão (conexão automática desligada).");
    }

    void criarRede() { criarRede(freqPedida); }

    private void criarRede(int frequencia) {
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES") != PackageManager.PERMISSION_GRANTED) {
            log("! Falta a permissão de dispositivos próximos (Wi-Fi). Abra o app e aceite.");
            estado("Falta a permissão de dispositivos próximos", false);
            return;
        }
        rede.criar(frequencia, new Rede.Pronta() {
            @Override public void rede(String ssid, String senha, String ip) {
                painel.enviarWifi(ssid, senha, ip);
                estado("Esperando o painel entrar no Wi-Fi…", true);
            }
        });
    }

    // ---------------------------------------------------------------- Painel.Ouvinte
    @Override public void log(String linha) {
        final String l = hora.format(new Date()) + "  " + linha;
        synchronized (this) {
            logTudo.append(l).append('\n');
            if (logTudo.length() > 4_000_000) logTudo.delete(0, 1_000_000);
            logTela.add(l);
            if (logTela.size() > 500) logTela.subList(0, logTela.size() - 400).clear();
            if (arquivoLog != null) {
                try { arquivoLog.write(l); arquivoLog.write('\n'); arquivoLog.flush(); } catch (Exception ignored) {}
            }
        }
        h.post(new Runnable() { @Override public void run() {
            Tela t = tela;
            if (t != null) t.novaLinha(l);
        }});
    }

    @Override public void estado(final String texto, final boolean ok) {
        estadoTexto = texto;
        estadoOk = ok;
        h.post(new Runnable() { @Override public void run() {
            Tela t = tela;
            if (t != null) t.novoEstado(texto, ok);
        }});
    }

    @Override public void painelPedeRede(int status, int frequencia, String json) {
        freqPedida = frequencia;
        if (status == 2) criarRede(frequencia);
        else if (status == 1) { log("O painel quer que o celular entre na rede DELE (ainda não implementado): " + json); estado("Este painel ainda não é compatível (envie o log)", false); }
        else if (status == 0) log("O painel diz que a rede já está pronta.");
    }

    @Override public void painelNaRede(String ip) {
        if (ip == null || ip.isEmpty() || ip.startsWith("0.") || ip.startsWith("127.")) {
            log("O painel ainda está pegando IP (" + ip + "), espero o próximo aviso.");
            return;
        }
        log("O painel está na rede com IP " + ip + ". Apresentando o celular…");
        rede.apresentar(ip);
    }
}
