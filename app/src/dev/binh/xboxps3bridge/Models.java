package dev.binh.xboxps3bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class Models {
    public static final int MAX_SLOTS = 4;

    public static final class SlotInfo {
        public int id;
        public boolean connected;
        public String evPath = "";
        public String macDisplay = "";
        public String uniq = "";
        public String vidPid = "";
        public String name = "";
        public int ledCmd;
        public int btn0;
        public int btn1;
        public int tl;
        public int tr;
        public int lx;
        public int ly;
        public int rx;
        public int ry;
        public int hatX;
        public int hatY;
        public int lastKey;
        public int lastKeyVal;

        public SlotInfo(int id) {
            this.id = id;
        }

        public String ledLabel() {
            if (ledCmd == 0) return "";
            int v = ledCmd & 0x0F;
            if (v == 0x02 || v == 0x06) return "LED P1";
            if (v == 0x03 || v == 0x07) return "LED P2";
            if (v == 0x04 || v == 0x08) return "LED P3";
            if (v == 0x05 || v == 0x09) return "LED P4";
            return String.format(Locale.US, "LED 0x%02X", ledCmd);
        }

        public String activeButtonsText() {
            List<String> list = new ArrayList<>();
            if ((btn1 & 0x10) != 0) list.add("A");
            if ((btn1 & 0x20) != 0) list.add("B");
            if ((btn1 & 0x40) != 0) list.add("X");
            if ((btn1 & 0x80) != 0) list.add("Y");
            if ((btn1 & 0x01) != 0) list.add("LB");
            if ((btn1 & 0x02) != 0) list.add("RB");
            if (tl > 25) list.add("LT " + (tl * 100 / 255) + "%");
            if (tr > 25) list.add("RT " + (tr * 100 / 255) + "%");
            if ((btn0 & 0x01) != 0) list.add("↑");
            if ((btn0 & 0x02) != 0) list.add("↓");
            if ((btn0 & 0x04) != 0) list.add("←");
            if ((btn0 & 0x08) != 0) list.add("→");
            if ((btn0 & 0x20) != 0) list.add("BACK");
            if ((btn0 & 0x10) != 0) list.add("START");
            if ((btn1 & 0x04) != 0) list.add("PS");
            if ((btn0 & 0x40) != 0) list.add("L3");
            if ((btn0 & 0x80) != 0) list.add("R3");
            if (list.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append(list.get(i));
            }
            return sb.toString();
        }
    }

    public static final class BridgeSnapshot {
        public boolean hasRoot;
        public boolean binaryInstalled;
        public boolean daemonAlive;
        public boolean usbEnabled;
        public boolean btEnabled;
        public boolean autoStart;
        public String usbVid = "";
        public String usbPid = "";
        public String usbState = "UNKNOWN";
        public int deadzone = 2500;
        public boolean grab = true;
        public boolean verbose = false;
        public int autoShutdownMin = 10;
        public boolean watchdogAlive;
        public String idleState = "";
        public int idleRemaining = -1;
        public boolean isDefaultHome;
        public final SlotInfo[] slots = new SlotInfo[] {
            new SlotInfo(0), new SlotInfo(1), new SlotInfo(2), new SlotInfo(3)
        };
        public final String[] pinnedUniq = new String[] { "", "", "", "" };

        public boolean isPs3UsbMode() {
            return "045e".equalsIgnoreCase(usbVid) && "0719".equalsIgnoreCase(usbPid);
        }

        public int connectedCount() {
            int c = 0;
            for (SlotInfo s : slots) if (s.connected) c++;
            return c;
        }
    }

    public static String reverseBtMac(String uniq) {
        if (uniq == null) return "";
        String[] parts = uniq.trim().split(":");
        if (parts.length != 6) return uniq.trim();
        for (String p : parts) {
            if (p.length() != 2) return uniq.trim();
        }
        return (parts[5] + ":" + parts[4] + ":" + parts[3] + ":"
                + parts[2] + ":" + parts[1] + ":" + parts[0]).toUpperCase(Locale.US);
    }

    public static String keyCodeHint(int code, String unmappedLabel) {
        if (code == 0) return "—";
        String name;
        switch (code) {
            case 304: name = "BTN_SOUTH (A)"; break;
            case 305: name = "BTN_EAST (B)"; break;
            case 306: name = "BTN_C (" + unmappedLabel + ")"; break;
            case 307: name = "BTN_NORTH (X)"; break;
            case 308: name = "BTN_WEST (Y)"; break;
            case 309: name = "BTN_Z (" + unmappedLabel + ")"; break;
            case 310: name = "BTN_TL (LB)"; break;
            case 311: name = "BTN_TR (RB)"; break;
            case 312: name = "BTN_TL2 (" + unmappedLabel + ")"; break;
            case 313: name = "BTN_TR2 (" + unmappedLabel + ")"; break;
            case 314: name = "BTN_SELECT (Back)"; break;
            case 315: name = "BTN_START (Start)"; break;
            case 316: name = "BTN_MODE (PS)"; break;
            case 317: name = "BTN_THUMBL (L3)"; break;
            case 318: name = "BTN_THUMBR (R3)"; break;
            case 158: name = "KEY_BACK (Back)"; break;
            case 172: name = "KEY_HOMEPAGE (PS)"; break;
            default: name = "KEY_" + code; break;
        }
        return String.format(Locale.US, "%d (0x%x) %s", code, code, name);
    }
}
