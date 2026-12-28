package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

class FlightTest {
    static Path write(String csv) throws IOException {
        Path file = Files.createTempFile("flight", ".csv.gz");
        file.toFile().deleteOnExit();
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
            out.write(("series,offset_us,value\n" + csv).getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    @Test
    void writesRowsInTheRequestedWindow() throws Exception {
        Flight f = Flight.load(write("accel_x,0,1.5\nbattery_v,100,12\naccel_x,200,1.7\n"));
        StringBuilder out = new StringBuilder();
        assertEquals(2, f.appendTsv(out, "a", "live", "v000", 1_000_000, 0, 200));
        assertEquals("a\tlive\tv000/accel_x\t1000000\t1.5\na\tlive\tv000/battery_v\t1000100\t12\n", out.toString());
    }

    @Test
    void consecutiveWindowsCoverEveryLoopExactlyOnce() throws Exception {
        Flight f = Flight.load(write("accel_x,0,1\naccel_x,3000,2\naccel_x,6000,3\n"));
        StringBuilder out = new StringBuilder();
        int rows = 0;
        for (long t = 0; t < 10 * f.loopUs(); t += 700) {
            rows += f.appendTsv(out, "a", "live", "v", 0, t, Math.min(t + 700, 10 * f.loopUs()));
        }
        assertEquals(30, rows);
        assertEquals(30, out.toString().lines().distinct().count());
    }

    @Test
    void refusesUnsortedInput() throws Exception {
        Path file = write("accel_x,100,1\naccel_x,0,2\n");
        assertThrows(IOException.class, () -> Flight.load(file));
    }
}
