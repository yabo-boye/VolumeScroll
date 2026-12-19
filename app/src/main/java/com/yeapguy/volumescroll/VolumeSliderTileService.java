package com.yeapguy.volumescroll;

import android.media.AudioManager;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Bloco "Volume" nas configuracoes rapidas: abre a barra de volume do sistema
 * (som de midia), para ajustar o som sem os botoes, que viram pagina.
 */
public class VolumeSliderTileService extends TileService {

    @Override
    public void onStartListening() {
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.updateTile();
        }
    }

    @Override
    public void onClick() {
        AudioManager audio = getSystemService(AudioManager.class);
        if (audio != null) {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI);
        }
    }
}
