package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ClientFormatTest {
    @Test
    void renamesAndConvertsBothWays() {
        String theirs = ClientFormat.toTheirs("n01\tlive\tv000/battery_v\t100\t12.5\nn01\tlive\tv000/altitude_m\t200\t3.048\n");
        assertEquals("v000/VBAT_MV\t100\t12500.0\nv000/ALT_FT\t200\t10.0\n", theirs);
        assertEquals("n01\tlive\tv000/battery_v\t100\t12.5\nn01\tlive\tv000/altitude_m\t200\t3.048\n",
                ClientFormat.toCentral("n01", theirs, 0));
    }

    @Test
    void dropsReadingsFromBeforeTheCutOff() {
        assertEquals("n01\tlive\tv000/battery_v\t100\t0.001\n",
                ClientFormat.toCentral("n01", "v000/VBAT_MV\t99\t1\nv000/VBAT_MV\t100\t1\n", 100));
    }

    @Test
    void refusesChannelsNobodyMapped() {
        assertThrows(IllegalArgumentException.class, () -> ClientFormat.toCentral("n01", "v000/MYSTERY\t1\t1\n", 0));
    }
}
