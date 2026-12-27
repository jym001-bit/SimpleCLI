package com.simplecli.tui;

import java.util.ArrayList;
import java.util.List;

public final class Simi {
    public enum Pose { IDLE, THINKING, WORKING, DONE }

    private Simi() {}

    /** Simi 的 18×12 像素图，每个半块字符显示两个垂直像素。 */
    public static List<String> lines(Pose pose, int frame) {
        String[] pixels = {
                "  M      MM       ",
                " MMM    MMM       ",
                " MDDM  MDDMMCCC   ",
                " MDMMMMMMMDMMCCC  ",
                " MMMMMMMMMM MMCMMM",
                " MMMDMMMDMM  MMMMM",
                "MCCMDMMMDMCM  MMM ",
                " CCCMMMMMCCCMMMM  ",
                "   CMMMMCC MMMM   ",
                "  DMMMMMMMDMMM    ",
                "  DDMMMMMDDM      ",
                "   DMD DMD        "
        };
        switch (pose) {
            case THINKING -> {
                int phase = frame % 12;
                if (phase == 3 || phase == 4) pixels[0] = "  M      M        ";
                if (phase == 7) pixels[5] = " MMMMMMMMMM  MMMMM";
                if (phase >= 6) pixels[2] = " MDDM  MDDMM CC   ";
            }
            case WORKING -> {
                if (frame % 2 == 0) {
                    pixels[9] = "  DCCMMMMMDMMM    ";
                    pixels[11] = "       DMD        ";
                } else {
                    pixels[9] = "  DMMMMCCMDMMM    ";
                    pixels[11] = "   DMD            ";
                }
            }
            case DONE -> {
                pixels[5] = " MMDDDMMDDD  MMMMM";
                pixels[6] = "MCCMMMMMMMCM  MMM ";
                if (frame == 1 || frame == 3) {
                    pixels[10] = "  DDDMMMDDDM      ";
                    pixels[11] = " ".repeat(18);
                } else if (frame == 2) {
                    System.arraycopy(pixels, 1, pixels, 0, pixels.length - 1);
                    pixels[10] = pixels[11] = " ".repeat(18);
                }
            }
            case IDLE -> { }
        }
        List<String> lines = new ArrayList<>();
        for (int row = 0; row < pixels.length; row += 2) {
            StringBuilder line = new StringBuilder();
            for (int col = 0; col < pixels[row].length(); col++) {
                char top = pixels[row].charAt(col);
                char bottom = pixels[row + 1].charAt(col);
                if (top == ' ' && bottom == ' ') {
                    line.append(' ');
                } else if (top == ' ') {
                    line.append(mascotColor(bottom, false)).append('▄').append("\u001b[0m");
                } else {
                    line.append(mascotColor(top, false));
                    if (bottom != ' ') {
                        line.append(mascotColor(bottom, true));
                    }
                    line.append('▀').append("\u001b[0m");
                }
            }
            lines.add(line.toString());
        }
        return lines;
    }

    private static String mascotColor(char pixel, boolean background) {
        String rgb = switch (pixel) {
            case 'M' -> "31;215;162";
            case 'D' -> "0;70;77";
            case 'C' -> "250;235;200";
            default -> throw new IllegalArgumentException("Unknown mascot pixel: " + pixel);
        };
        return "\u001b[" + (background ? "48" : "38") + ";2;" + rgb + "m";
    }
}
