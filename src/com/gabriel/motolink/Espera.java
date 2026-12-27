package com.gabriel.motolink;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Conexão automática: com o app fechado, espera a moto ligar e conecta sozinho.
 *
 * Como cada painel aparece:
 *  · painéis "EC…" (Bluetooth): o chip do Bluetooth procura os anúncios deles com filtro, gastando pouco,
 *    e avisa na hora, mesmo com a tela apagada;
 *  · painéis de QR code (Wi-Fi Direct "ZT…"): uma olhada de 8 s na lista de aparelhos Wi-Fi Direct a cada minuto;
 *  · painéis que pedem o hotspot: o app percebe quando o hotspot do celular é ligado e começa a procurar.
 *
 * Quando o usuário desconecta pelo botão com a moto ligada, a espera só volta a valer depois que o painel some
 * (moto desligada): senão o app reconectaria na mesma hora.
 */
final class Espera {

    private static final long CICLO = 60_000, SUMIR = 120_000;

    private final Context ctx;
    private final Sessao s;
    private final Handler h = new Handler(Looper.getMainLooper());
    private volatile boolean ativa;
    private boolean sumiu, hotspotAntes, espiando, avisouServidor;
    private long inicio, vistoEm;

    Espera(Context c, Sessao sessao) { ctx = c.getApplicationContext(); s = sessao; }

    // ---------------------------------------------------------------- preferências
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("auto", Context.MODE_PRIVATE); }

    /** Conexão automática ligada? (vem ligada) */
    static boolean ligada(Context c) { return prefs(c).getBoolean("ligado", true); }

    static void ligar(Context c, boolean v) { prefs(c).edit().putBoolean("ligado", v).apply(); }

    /** Como o painel desta moto foi achado da última vez que deu imagem: bluetooth, wifi ou hotspot. */
    static String tipo(Context c) { return prefs(c).getString("tipo", null); }

    static void lembrarTipo(Context c, String tipo) {
        if (tipo != null && !tipo.equals(tipo(c))) prefs(c).edit().putString("tipo", tipo).apply();
    }

    boolean ativa() { return ativa; }

    // ---------------------------------------------------------------- espera
    void comecar(boolean depoisDeSumir) {
        if (ativa || s.ativa() || !ligada(ctx)) return;
        ativa = true;
        sumiu = !depoisDeSumir;
        inicio = SystemClock.elapsedRealtime();
        vistoEm = 0;
        espiando = false;
        avisouServidor = false;
        String t = tipo(ctx);
        // hotspot já ligado: num painel de hotspot isso já é o sinal (menos logo depois de desconectar pelo botão)
        hotspotAntes = s.rede.ipDoHotspot() != null && (depoisDeSumir || !"hotspot".equals(t));
        Servico.esperar(ctx);
        s.log("Conexão automática: esperando a moto ligar"
                + (t == null ? "" : " (painel por " + nomeTipo(t) + ")")
                + (depoisDeSumir ? ". Desconectado pelo botão: só reconecto depois que a moto desligar." : "…"));
        s.estado(depoisDeSumir ? "Conecta sozinho na próxima vez que a moto ligar" : "Esperando a moto ligar…", false);
        s.painel.esperarAnuncio(new Runnable() { @Override public void run() { visto("Bluetooth"); } });
        h.removeCallbacks(ciclo);
        h.postDelayed(ciclo, 5000);
    }

    void parar() {
        if (!ativa) return;
        ativa = false;
        h.removeCallbacks(ciclo);
        s.painel.pararEspera();
    }

    static String nomeTipo(String t) {
        return "bluetooth".equals(t) ? "Bluetooth" : "hotspot".equals(t) ? "hotspot do celular" : "Wi-Fi Direct";
    }

    private void visto(String como) {
        if (!ativa) return;
        long agora = SystemClock.elapsedRealtime();
        if (!sumiu) { vistoEm = agora; return; }       // desconectou pelo botão: espera a moto desligar primeiro
        parar();
        s.motoLigou(como);
    }

    private final Runnable ciclo = new Runnable() {
        @Override public void run() {
            if (!ativa) return;
            long agora = SystemClock.elapsedRealtime();
            if (!sumiu) {
                long ultimo = vistoEm > 0 ? vistoEm : inicio;
                if (agora - ultimo > SUMIR) {
                    sumiu = true;
                    s.log("Conexão automática: a moto desligou. Na próxima vez que ela ligar, conecto sozinho.");
                    s.estado("Esperando a moto ligar…", false);
                }
            }
            // lembrete do servidor do Android Auto: some sozinho quando o servidor é ligado
            Boolean servidor = AndroidAuto.servidorLigadoAgora();
            if (Boolean.TRUE.equals(servidor)) {
                if (avisouServidor) s.log("Servidor do Android Auto ligado ✓");
                avisouServidor = false;
                Lembrete.tirarServidor(ctx);
            }
            // hotspot: ligar o hotspot é o sinal de que a pessoa vai andar (painéis que entram no hotspot)
            boolean hs = s.rede.ipDoHotspot() != null;
            if (hs && !hotspotAntes) {
                hotspotAntes = true;
                visto("hotspot do celular");
                return;
            }
            hotspotAntes = hs;
            // Wi-Fi Direct: painéis de QR code (só se o painel desta moto não for de Bluetooth)
            String t = tipo(ctx);
            if (!espiando && !"bluetooth".equals(t) && !"hotspot".equals(t) && s.temPermissaoWifi()) {
                espiando = true;
                s.rede.espiarWifiDirect(new Rede.Visto() {
                    @Override public void painel(boolean viu, String nome) {
                        espiando = false;
                        if (viu) visto("Wi-Fi Direct (" + nome + ")");
                    }
                });
            }
            h.postDelayed(this, sumiu ? CICLO : CICLO / 2);
        }
    };
}
