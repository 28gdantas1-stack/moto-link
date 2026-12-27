package com.gabriel.motolink;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * O celular ligou (ou o Moto Link foi atualizado):
 *  · lembra de ligar o servidor do Android Auto, que sempre desliga quando o celular reinicia;
 *  · volta a esperar a moto, se a conexão automática estiver ligada.
 */
public class Inicio extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i.getAction();
        Sessao s = Sessao.de(c);
        s.log("Início: " + a);
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) && Lembrete.aaPreparado(c))
            Lembrete.servidorDesligado(c, "Ligue o servidor do Android Auto",
                    "O celular reiniciou e o Android Auto desligou o servidor dele. Toque aqui, depois em ⋮ → "
                    + "\"Iniciar servidor da unidade principal\". Faça isso antes de sair de moto.");
        if (Espera.ligada(c) && !s.ativa() && s.podeProcurar()) s.espera.comecar(false);
    }
}
