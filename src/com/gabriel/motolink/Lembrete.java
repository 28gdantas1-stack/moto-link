package com.gabriel.motolink;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Avisos que pedem uma ação: ligar o servidor do Android Auto (ele desliga quando o celular reinicia). */
final class Lembrete {

    private static final String CANAL = "avisos";
    private static final int ID_SERVIDOR = 2;
    static final String ABRIR_AA = "abrirAA";

    private Lembrete() {}

    private static NotificationManager nm(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CANAL) == null) {
            NotificationChannel ch = new NotificationChannel(CANAL, "Avisos do Android Auto", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Lembra de ligar o servidor do Android Auto depois que o celular reinicia.");
            nm.createNotificationChannel(ch);
        }
        return nm;
    }

    /** Mostra (ou atualiza) o lembrete. Tocar nele abre o Moto Link, que abre a tela certa do Android Auto. */
    static void servidorDesligado(Context c, String titulo, String texto) {
        NotificationManager nm = nm(c);
        if (nm == null) return;
        Intent abrir = new Intent(c, MainActivity.class).putExtra(ABRIR_AA, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 1, abrir, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CANAL) : new Notification.Builder(c);
        b.setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(titulo)
                .setContentText(texto)
                .setStyle(new Notification.BigTextStyle().bigText(texto))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, "Ligar agora", pi).build());
        try { nm.notify(ID_SERVIDOR, b.build()); } catch (Exception ignored) {}
        Sessao.de(c).log("Lembrete: " + titulo);
    }

    static void tirarServidor(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) try { nm.cancel(ID_SERVIDOR); } catch (Exception ignored) {}
    }

    /** O usuário já preparou o Android Auto (modo desenvolvedor) alguma vez? Só então faz sentido lembrar. */
    static boolean aaPreparado(Context c) {
        android.content.SharedPreferences g = c.getSharedPreferences("guia", Context.MODE_PRIVATE);
        return g.getBoolean("devOk", false) || g.getBoolean("aaOk", false);
    }
}
