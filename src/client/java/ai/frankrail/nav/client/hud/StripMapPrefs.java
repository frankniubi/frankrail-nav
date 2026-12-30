package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.MtrStripMapModel.StripMapPosition;

/** What the panels and all four settings surfaces need from the config. {@code ClientNavState} implements it. */
public interface StripMapPrefs {

    StripMapPosition stripMapPosition();

    /** 0 (solid) to 80, in steps of 5. */
    int stripMapTransparency();

    /** Takes effect on the next frame. {@link #saveStripMap} writes it to disk. */
    void previewStripMap(StripMapPosition position, int transparency);

    void saveStripMap();
}
