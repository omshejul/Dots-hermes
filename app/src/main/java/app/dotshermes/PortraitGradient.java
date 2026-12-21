package app.dotshermes;

/** Top, middle and bottom of the custom portrait backing. Independent of Android for resource generation. */
public final class PortraitGradient {
    private PortraitGradient() {}

    public static int[] colors(int rgb) {
        int r = rgb >> 16 & 255, g = rgb >> 8 & 255, b = rgb & 255;
        float brightness = (float) Math.sqrt(.213f * r * r + .715f * g * g + .072f * b * b);
        // Fade the correction out above the dark range. The original black gradient
        // went from silver to black halfway down, hiding the edge of Menaka's hair.
        float dark = Math.max(0f, 1f - brightness / 116f);
        float highlight = .84f - .32f * dark;
        float middle = .37f * dark;
        float shade = .2f * (1f - dark);
        int[] stops = {0xff000000, 0xff000000, 0xff000000};
        for (int shift = 0; shift <= 16; shift += 8) {
            int channel = rgb >> shift & 255;
            // Restore some of the hue that lightening deep reds, blues and greens removes.
            float chroma = (channel - brightness) * dark * .43f;
            stops[0] |= tint(channel, highlight, chroma) << shift;
            stops[1] |= tint(channel, middle, chroma) << shift;
            stops[2] |= (int) (channel * (1f - shade)) << shift;
        }
        return stops;
    }

    private static int tint(int channel, float white, float chroma) {
        int lightened = (int) (channel * (1f - white) + 255 * white);
        return Math.max(0, Math.min(255, (int) (lightened + chroma)));
    }
}
