import com.livetts.android.tts.G2P;
import com.livetts.android.tts.G2PResult;
import com.livetts.android.tts.TtsText;
import com.livetts.android.tts.VitsAlign;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A2 staging cross-check harness (desktop JVM, no Android device).
 *
 * Loads the Kotlin classes compiled from docs/tts/kotlin, fills G2P's private
 * dictionaries through reflection (the real loader needs AssetManager), then
 * runs the same inputs as probe/kotlin_crosscheck.py and writes the Kotlin
 * results next to the expected files.
 *
 * This proves the port, not the Android packaging: the ONNX session calls and
 * AudioTrack are not exercised here (those need the emulator and are covered by
 * TtsSelfTest).
 *
 * Usage:
 *   java -cp "<out>;<classes>;<kotlin-stdlib>;<android.jar>" Harness <dataDir>
 */
public final class Harness {

    private static Path data;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Harness <dataDir>");
            System.exit(2);
        }
        data = Paths.get(args[0]);

        runG2p();
        runVitsAlign();
        System.out.println("harness done: " + data.toAbsolutePath());
    }

    // ------------------------------------------------------------------- G2P

    private static void runG2p() throws Exception {
        List<String> symbols = lines("symbols.txt");
        G2P g2p = new G2P(symbols, true);

        Map<String, List<String>> kanaMap = new HashMap<>();
        for (String line : lines("kana.tsv")) {
            String[] parts = line.split("\t", -1);
            List<String> phonemes = new ArrayList<>(parts.length - 1);
            for (int i = 1; i < parts.length; i++) {
                phonemes.add(parts[i]);
            }
            kanaMap.put(parts[0], phonemes);
        }
        // Same three overrides as G2P.load().
        kanaMap.put("は", Arrays.asList("w", "a"));
        kanaMap.put("へ", Arrays.asList("e"));
        kanaMap.remove("ー");

        Map<String, String> accent = new HashMap<>();
        int maxKeyLen = 1;
        for (String line : lines("accent.tsv")) {
            int tab = line.indexOf('\t');
            String word = line.substring(0, tab);
            accent.put(word, line.substring(tab + 1));
            maxKeyLen = Math.max(maxKeyLen, word.length());
        }

        setField(g2p, "kanaMap", kanaMap);
        setField(g2p, "accent", accent);
        setField(g2p, "maxKeyLen", maxKeyLen);

        StringBuilder out = new StringBuilder();
        for (String text : lines("tests.txt")) {
            G2PResult result = g2p.textToIds(TtsText.INSTANCE.normalize(text));
            out.append(text).append('\t').append(result.getPhonemes()).append('\t');
            int[] ids = result.getIds();
            for (int i = 0; i < ids.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(ids[i]);
            }
            out.append('\n');
        }
        write("kotlin_g2p.tsv", out.toString());
        System.out.println("G2P: " + lines("tests.txt").size() + " cases, maxKeyLen=" + maxKeyLen
                + ", kana=" + kanaMap.size() + ", accent=" + accent.size());
    }

    // ------------------------------------------------------------- host maths

    private static void runVitsAlign() throws Exception {
        float[] mP = floats("m_p.bin");
        float[] logsP = floats("logs_p.bin");
        float[] logw = floats("logw.bin");
        float[] xMask = floats("x_mask.bin");
        final int tokens = 67;

        int[] wCeil = VitsAlign.INSTANCE.wCeil(logw, xMask, tokens, 1.0f);
        int frames = 0;
        for (int value : wCeil) {
            frames += value;
        }
        writeInts("kotlin_wceil.bin", wCeil);

        float[] zp0 = VitsAlign.INSTANCE.expandAndNoise(mP, logsP, wCeil, tokens, frames, 0.0f, null);
        writeFloats("kotlin_zp0.bin", zp0);

        VitsAlign.Gauss gauss = new VitsAlign.Gauss(0x12345678L);
        float[] zpNoise = VitsAlign.INSTANCE.expandAndNoise(mP, logsP, wCeil, tokens, frames, 0.667f, gauss);
        writeFloats("kotlin_zp0667.bin", zpNoise);

        VitsAlign.Gauss seqGen = new VitsAlign.Gauss(0x12345678L);
        StringBuilder seq = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            seq.append(String.format(Locale.US, "%.17g%n", seqGen.next()));
        }
        write("kotlin_gauss.txt", seq.toString());

        System.out.println("VitsAlign: tokens=" + tokens + " frames=" + frames
                + " z_p=" + zp0.length + " floats");
    }

    // ------------------------------------------------------------------ utils

    private static List<String> lines(String name) throws IOException {
        return Files.readAllLines(data.resolve(name), StandardCharsets.UTF_8);
    }

    private static void write(String name, String text) throws IOException {
        Files.write(data.resolve(name), text.getBytes(StandardCharsets.UTF_8));
    }

    private static float[] floats(String name) throws IOException {
        byte[] raw = Files.readAllBytes(data.resolve(name));
        FloatBuffer buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] values = new float[buffer.remaining()];
        buffer.get(values);
        return values;
    }

    private static void writeFloats(String name, float[] values) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        buffer.asFloatBuffer().put(values);
        Files.write(data.resolve(name), buffer.array());
    }

    private static void writeInts(String name, int[] values) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        buffer.asIntBuffer().put(values);
        Files.write(data.resolve(name), buffer.array());
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private Harness() {
    }
}
