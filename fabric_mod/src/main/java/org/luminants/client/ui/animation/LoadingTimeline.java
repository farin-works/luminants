package org.luminants.client.ui.animation;

/** Pure monotonic timeline for the native port of temps/src/motion.js. */
public final class LoadingTimeline {
    public enum TextPhase {
        AUTHORIZATION("АВТОРИЗАЦИЯ"), SESSION_CHECK("ПРОВЕРКА СЕССИИ");
        public final String text;
        TextPhase(String text) { this.text = text; }
    }
    public record Frame(TextPhase phase, float textOpacity, float textOffset, float time,
                        float scale, float mark, float frame, float split, float seed,
                        float bars, float traces, float guide, float packet, float travel) {}

    private LoadingTimeline() {}

    public static Frame sample(long elapsedNanos, boolean reduced) {
        float ms = Math.max(0,elapsedNanos)/1_000_000f;
        TextPhase text = ms < 1400 ? TextPhase.AUTHORIZATION : TextPhase.SESSION_CHECK;
        float textMs = text == TextPhase.AUTHORIZATION ? ms : ms-1400;
        float appear = reduced ? 1 : out(phase(textMs,0,280));
        float disappear = text == TextPhase.AUTHORIZATION && !reduced ? 1-phase(ms,1120,1400) : 1;
        float t = reduced ? 0 : (Math.max(0,elapsedNanos)%3_400_000_000L)/1_000_000f;
        float collapse = inOut(phase(t,1820,2050));
        float assemble = out(phase(t,2610,2820));
        return new Frame(text,appear*disappear, reduced?0:12*(1-appear),t,
                t<2370?mix(1,.055f,collapse):mix(.055f,1,assemble),
                1-phase(t,2010,2070)+phase(t,2590,2680),
                envelope(t,1530,1740,1980,2210),out(phase(t,1900,2180)),
                envelope(t,2020,2050,2340,2420),envelope(t,2370,2480,2560,2700),
                envelope(t,2530,2630,2810,3030),envelope(t,2750,2830,3020,3400),
                1-phase(t,1900,2170)+phase(t,2700,2860),
                t<2370?out(phase(t,100,1870)):(1-out(phase(t,2680,3000)))*phase(t,2680,2760));
    }
    public static float phase(float t,float a,float b) { return Math.max(0,Math.min(1,(t-a)/(b-a))); }
    public static float out(float p) { return 1-(float)Math.pow(1-p,4); }
    private static float inOut(float p) { return p<.5f?8*p*p*p*p:1-(float)Math.pow(-2*p+2,4)/2; }
    private static float mix(float a,float b,float p) { return a+(b-a)*p; }
    private static float envelope(float t,float a,float b,float c,float d) { return phase(t,a,b)*(1-phase(t,c,d)); }
}
