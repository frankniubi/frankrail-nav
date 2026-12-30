package ai.frankrail.nav.core;

public enum TurnAction {
    STRAIGHT("直行", "Continue straight"),
    SLIGHT_LEFT("稍向左转", "Bear left"),
    LEFT("左转", "Turn left"),
    SHARP_LEFT("向左急转", "Sharp left"),
    SLIGHT_RIGHT("稍向右转", "Bear right"),
    RIGHT("右转", "Turn right"),
    SHARP_RIGHT("向右急转", "Sharp right"),
    U_TURN("掉头", "Make a U-turn"),
    RAMP_UP("驶上匝道", "Take ramp"),
    TUNNEL_DOWN("进入隧道", "Enter tunnel"),
    ENTER_STATION("进站乘车", "Enter station"),
    BOARD_TRANSIT("站台上车", "Board transit"),
    TRANSFER_TRANSIT("站内换乘", "Transfer"),
    EXIT_STATION("出站步行", "Exit station"),
    ARRIVE("到达目的地", "Arrive at destination");

    private final String labelZh;
    private final String labelEn;

    TurnAction(String labelZh, String labelEn) {
        this.labelZh = labelZh;
        this.labelEn = labelEn;
    }

    public String labelZh() {
        return labelZh;
    }

    public String labelEn() {
        return labelEn;
    }

    public String label(boolean zh) {
        return zh ? labelZh : labelEn;
    }
}
