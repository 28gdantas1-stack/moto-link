package com.gabriel.motolink;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Gera a imagem que vai para o painel: desenha uma tela de teste num Surface, codifica em H.264
 * (MediaCodec por hardware) e guarda os quadros numa fila. O painel puxa um quadro por vez.
 * Cada quadro-chave sai com SPS/PPS na frente, para o painel conseguir começar a decodificar.
 */
final class Video {

    interface Log { void log(String s); }

    private final int w, h;
    private final Log log;
    private MediaCodec codec;
    private Surface entrada;
    private HandlerThread desenho;
    private Handler hd;
    private Thread saida;
    private volatile boolean rodando;
    private byte[] cabecalho;                      // SPS + PPS
    private final ArrayDeque<byte[]> fila = new ArrayDeque<>();
    private boolean esperandoChave = true;
    private long quadros, enviados;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final SimpleDateFormat relogio = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);

    private final int taxa;
    private final boolean padrao;       // true = tela de teste desenhada aqui; false = imagem vem de fora (Android Auto)

    Video(int largura, int altura, int bits, Log l) { this(largura, altura, bits, l, true); }

    Video(int largura, int altura, int bits, Log l, boolean telaDeTeste) {
        w = largura & ~15;
        h = altura & ~15;
        taxa = bits;
        log = l;
        padrao = telaDeTeste;
    }

    boolean padrao() { return padrao; }

    /** Superfície de entrada do codificador (para quem vai desenhar nela por fora, via OpenGL). */
    Surface superficie() { return entrada; }

    byte[] cabecalho() { return cabecalho; }

    int largura() { return w; }
    int altura() { return h; }
    boolean rodando() { return rodando; }

    /**
     * Modo de vídeo compatível: codificador e decodificador por software, do próprio Android. Num POCO X5 Pro
     * (Snapdragon 778G, Android 14) o serviço de vídeo da Qualcomm morria ~0,4 s depois de começar a codificar,
     * e o Android fechava o app junto. O de software roda num processo separado e não tem esse problema.
     */
    static volatile boolean software;
    /** O modo com que este codificador foi criado. */
    private volatile boolean swAtual;

    static MediaCodec novoCodificador() throws java.io.IOException {
        if (software) {
            for (String n : new String[]{"c2.android.avc.encoder", "OMX.google.h264.encoder"}) {
                try { return MediaCodec.createByCodecName(n); } catch (Exception ignored) {}
            }
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
    }

    static MediaCodec novoDecodificador() throws java.io.IOException {
        if (software) {
            for (String n : new String[]{"c2.android.avc.decoder", "OMX.google.h264.decoder"}) {
                try { return MediaCodec.createByCodecName(n); } catch (Exception ignored) {}
            }
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
    }

    synchronized void iniciar() throws Exception {
        if (rodando) return;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, taxa);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);            // tempo real
        swAtual = software;                                   // trocar o modo no meio da conexão só vale na próxima
        codec = novoCodificador();
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            // alguns codificadores não aceitam perfil/nível: tenta sem
            log.log("  (codificador recusou o perfil, tentando o padrão)");
            f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, taxa);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        entrada = codec.createInputSurface();
        codec.start();
        rodando = true;
        log.log("Vídeo: codificador " + codec.getName() + " " + w + "x" + h + " a " + (taxa / 1000) + " kbit/s iniciado.");

        saida = new Thread(new Runnable() { @Override public void run() { drenar(); } }, "video-saida");
        saida.start();
        if (!padrao) return;
        desenho = new HandlerThread("video-desenho", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        desenho.start();
        hd = new Handler(desenho.getLooper());
        proximoDesenho = SystemClock.uptimeMillis();
        hd.post(quadro);
    }

    private long proximoDesenho, ultimoDesenho, ultimaSaida;
    private int avisos;
    int descartes;

    private void aviso(String s) { if (avisos++ < 40) log.log(s); }

    /** Desenha a tela de teste 25 vezes por segundo, em ritmo fixo. */
    private final Runnable quadro = new Runnable() {
        @Override public void run() {
            if (!rodando) return;
            long agora = SystemClock.uptimeMillis();
            if (ultimoDesenho > 0 && agora - ultimoDesenho > 300)
                aviso("  ⚠ celular: o desenho da imagem atrasou " + (agora - ultimoDesenho) + " ms");
            ultimoDesenho = agora;
            if (swAtual) {
                desenharGl();                                // modo compatível: OpenGL, sem o desenhista de telas do Android
            } else {
                try {
                    Canvas c = entrada.lockHardwareCanvas();
                    try { desenhar(c); } finally { entrada.unlockCanvasAndPost(c); }
                } catch (Exception e) {
                    aviso("! desenho: " + e.getMessage());
                }
            }
            proximoDesenho += 40;
            if (proximoDesenho < agora) proximoDesenho = agora + 40;
            hd.postAtTime(this, proximoDesenho);
        }
    };

    private void desenhar(Canvas c) { desenharTela(c, w, h, p, relogio, enviados); }

    // ---------------------------------------------------------------- tela de espera por OpenGL (modo compatível)
    /*
     * O mesmo caminho que a ponte do Android Auto usa: um contexto OpenGL desenhando direto na entrada do
     * codificador (EGL_RECORDABLE_ANDROID). Aqui só limpa a tela de preto; sem texto.
     */
    private android.opengl.EGLDisplay eglD;
    private android.opengl.EGLContext eglC;
    private android.opengl.EGLSurface eglS;
    private boolean eglFalhou;

    private void desenharGl() {
        if (eglFalhou) return;
        try {
            if (eglS == null) {
                eglD = android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY);
                int[] ver = new int[2];
                android.opengl.EGL14.eglInitialize(eglD, ver, 0, ver, 1);
                int[] atr = {android.opengl.EGL14.EGL_RED_SIZE, 8, android.opengl.EGL14.EGL_GREEN_SIZE, 8,
                        android.opengl.EGL14.EGL_BLUE_SIZE, 8, android.opengl.EGL14.EGL_ALPHA_SIZE, 8,
                        android.opengl.EGL14.EGL_RENDERABLE_TYPE, android.opengl.EGL14.EGL_OPENGL_ES2_BIT,
                        0x3142 /* EGL_RECORDABLE_ANDROID */, 1, android.opengl.EGL14.EGL_NONE};
                android.opengl.EGLConfig[] cf = new android.opengl.EGLConfig[1];
                int[] n = new int[1];
                if (!android.opengl.EGL14.eglChooseConfig(eglD, atr, 0, cf, 0, 1, n, 0) || n[0] == 0) throw new RuntimeException("sem config EGL");
                eglC = android.opengl.EGL14.eglCreateContext(eglD, cf[0], android.opengl.EGL14.EGL_NO_CONTEXT,
                        new int[]{android.opengl.EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, android.opengl.EGL14.EGL_NONE}, 0);
                eglS = android.opengl.EGL14.eglCreateWindowSurface(eglD, cf[0], entrada, new int[]{android.opengl.EGL14.EGL_NONE}, 0);
                if (eglS == null || eglS == android.opengl.EGL14.EGL_NO_SURFACE) throw new RuntimeException("sem superfície EGL");
                android.opengl.EGL14.eglMakeCurrent(eglD, eglS, eglS, eglC);
                log.log("  Vídeo: tela de espera por OpenGL (modo compatível).");
            }
            android.opengl.GLES20.glClearColor(0f, 0f, 0f, 1f);
            android.opengl.GLES20.glClear(android.opengl.GLES20.GL_COLOR_BUFFER_BIT);
            android.opengl.EGLExt.eglPresentationTimeANDROID(eglD, eglS, System.nanoTime());
            android.opengl.EGL14.eglSwapBuffers(eglD, eglS);
        } catch (Exception e) {
            eglFalhou = true;
            aviso("! desenho OpenGL: " + e.getMessage());
        }
    }

    private void soltarGl() {
        try {
            if (eglD != null) {
                android.opengl.EGL14.eglMakeCurrent(eglD, android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_CONTEXT);
                if (eglS != null) android.opengl.EGL14.eglDestroySurface(eglD, eglS);
                if (eglC != null) android.opengl.EGL14.eglDestroyContext(eglD, eglC);
            }
        } catch (Exception ignored) {}
        eglS = null; eglC = null;
    }

    /** Aviso discreto no painel enquanto o Android Auto não chega (vazio = tela preta). */
    static volatile String mensagemEspera = "";

    /** Tela de espera: preta. Só mostra um aviso pequeno se houver algo para o usuário fazer. */
    static void desenharTela(Canvas c, int w, int h, Paint p, SimpleDateFormat relogio, long enviados) {
        c.drawColor(0xFF000000);
        String m = mensagemEspera;
        if (m == null || m.isEmpty()) return;
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setColor(0xFF2BD47E);
        p.setTextSize(h * 0.09f);
        c.drawText(Variante.NOME, w / 2f, h * 0.46f, p);
        p.setTypeface(Typeface.DEFAULT);
        p.setColor(0xFF9A9AA6);
        p.setTextSize(h * 0.06f);
        c.drawText(m, w / 2f, h * 0.60f, p);
    }

    long enviados() { return enviados; }

    /** Lê o que o codificador produz e guarda na fila. */
    private void drenar() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (rodando) {
            int i;
            try { i = codec.dequeueOutputBuffer(info, 20_000); } catch (Exception e) { if (rodando) aviso("! codificador parou: " + e); break; }
            if (i < 0) continue;
            long agora = SystemClock.uptimeMillis();
            if (ultimaSaida > 0 && agora - ultimaSaida > 300)
                aviso("  ⚠ celular: o codificador ficou " + (agora - ultimaSaida) + " ms sem entregar imagem");
            ultimaSaida = agora;
            ByteBuffer b = codec.getOutputBuffer(i);
            byte[] d = new byte[info.size];
            if (b != null) { b.position(info.offset); b.get(d, 0, info.size); }
            codec.releaseOutputBuffer(i, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                cabecalho = d;
                log.log("Vídeo: SPS/PPS prontos (" + d.length + " bytes)" + perfil(d) + ": " + hex(d, 64));
                diagQuadros = 0;
                continue;
            }
            boolean chave = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            if (diagQuadros < 3) {                     // diagnóstico: como o codificador monta os primeiros quadros
                diagQuadros++;
                log.log("  quadro " + diagQuadros + (chave ? " (chave)" : "") + ": " + nals(d) + " · início " + hex(d, 12));
            }
            if (chave && cabecalho != null) {
                byte[] j = new byte[cabecalho.length + d.length];
                System.arraycopy(cabecalho, 0, j, 0, cabecalho.length);
                System.arraycopy(d, 0, j, cabecalho.length, d.length);
                d = j;
            }
            quadros++;
            synchronized (fila) {
                if (esperandoChave) {
                    if (!chave) continue;              // o painel só pode começar num quadro-chave
                    esperandoChave = false;
                }
                fila.add(d);
                if (fila.size() > 8) {                 // painel atrasou mais de ~1/3 s: joga fora o atraso
                    fila.clear();                      // e recomeça num quadro-chave (imagem volta ao vivo)
                    esperandoChave = true;
                    descartes++;
                    pedirChave();
                }
                fila.notifyAll();
            }
        }
    }

    private int diagQuadros;

    static String hex(byte[] d, int max) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < d.length && i < max; i++) s.append(String.format("%02X ", d[i] & 0xFF));
        if (d.length > max) s.append("…");
        return s.toString().trim();
    }

    /** Perfil e nível do H.264, lidos do SPS (NAL 7). */
    static String perfil(byte[] d) {
        for (int i = 0; i + 7 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && (d[i + 3] & 0x1F) == 7) {
                int p = d[i + 4] & 0xFF, c = d[i + 5] & 0xFF, n = d[i + 6] & 0xFF;
                String nome = p == 66 ? ((c & 0x40) != 0 ? "Constrained Baseline" : "Baseline") : p == 77 ? "Main" : p == 100 ? "High" : "perfil " + p;
                return " · " + nome + " nível " + (n / 10) + "." + (n % 10) + " (flags 0x" + Integer.toHexString(c) + ")";
            }
        }
        return " · sem SPS";
    }

    /** Lista os pedaços (NAL) de um quadro: tipo(tamanho). 5 = quadro-chave, 1 = quadro normal, 6 = SEI, 7/8 = SPS/PPS, 9 = AUD. */
    static String nals(byte[] d) {
        StringBuilder s = new StringBuilder("NAL");
        int ini = -1, tipo = 0, n = 0;
        for (int i = 0; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                int ic = i > 0 && d[i - 1] == 0 ? i - 1 : i;
                if (ini >= 0) { s.append(' ').append(tipo).append('(').append(ic - ini).append(')'); n++; }
                ini = i + 3; tipo = d[i + 3] & 0x1F; i += 2;
                if (n >= 10) { s.append(" …"); return s.toString(); }
            }
        }
        if (ini >= 0) s.append(' ').append(tipo).append('(').append(d.length - ini).append(')');
        else s.append(" sem código de início (").append(d.length).append(" bytes)");
        return s.toString();
    }

    /** O painel começou a puxar: recomeça a fila num quadro-chave. */
    void reiniciarFila() {
        synchronized (fila) {
            fila.clear();
            esperandoChave = true;
        }
        pedirChave();
    }

    /**
     * Antes pedia um quadro-chave na hora ao codificador (PARAMETER_KEY_REQUEST_SYNC_FRAME). Num POCO X5 Pro
     * (Snapdragon 778G, Android 14) esse pedido derrubou o serviço de vídeo do sistema (HIDL DEAD_OBJECT) e o
     * Android fechou o app. Como o codificador já gera um quadro-chave por segundo (KEY_I_FRAME_INTERVAL = 1),
     * basta esperar o próximo: o painel recebe a imagem no máximo 1 s depois.
     */
    void pedirChave() {}

    /** Próximo quadro para o painel (espera até 'ms'); null se não tiver. */
    byte[] proximo(long ms) {
        synchronized (fila) {
            if (fila.isEmpty()) {
                try { fila.wait(ms); } catch (InterruptedException ignored) {}
            }
            byte[] d = fila.poll();
            if (d != null) enviados++;
            return d;
        }
    }

    synchronized void parar() {
        rodando = false;
        if (hd != null && eglS != null) {
            final java.util.concurrent.CountDownLatch fim = new java.util.concurrent.CountDownLatch(1);
            hd.post(new Runnable() { @Override public void run() { soltarGl(); fim.countDown(); } });
            try { fim.await(500, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        try { if (desenho != null) desenho.quitSafely(); } catch (Exception ignored) {}
        try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
        try { if (entrada != null) entrada.release(); } catch (Exception ignored) {}
        codec = null;
        synchronized (fila) { fila.clear(); fila.notifyAll(); }
    }
}
