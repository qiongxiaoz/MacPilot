package lab.macpilot;

import java.io.*;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Collections;

public class PairingTest {
    public static void main(String[] args) throws Exception {
        String suffix = "|" + String.join("", Collections.nCopies(32,"a1"))
                + "|" + String.join("", Collections.nCopies(32,"b2"));
        for (String bad : new String[]{"http://host.example","https://host.example/path",
                "https://host.example@another.org","https://127.0.0.1","https://host.example:443"}) {
            try {
                new Pairing("lab07|" + bad + suffix);
                throw new AssertionError("bad origin");
            } catch (IllegalArgumentException expected) {}
        }
        Pairing pair = new Pairing("lab07|https://host.example" + suffix);
        try {
            pair.exportRecord();
            throw new AssertionError("persisted a QR as device identity");
        } catch (IllegalStateException expected) {}
        Pairing saved = Pairing.restore("device07|https://host.example" + suffix);
        try {
            new Pairing(saved.exportRecord());
            throw new AssertionError("trusted a device record as a QR");
        } catch (IllegalArgumentException expected) {}
        Pairing moved = saved.withOrigin("https://another.example");
        String id = pair.round();
        if (!moved.origin.equals("https://another.example") ||
                !moved.available(id,saved.seal(id,"presence","ready")))
            throw new AssertionError("changing the service lost the device identity");
        try {
            saved.withOrigin("http://another.example");
            throw new AssertionError("insecure directory");
        } catch (IllegalArgumentException expected) {}
        String box = pair.seal(id, "join", "cellular");
        if (box.length()!=72 || !pair.open(id, "join", box).equals("cellular"))
            throw new AssertionError();
        for (String[] bad : Arrays.asList(new String[]{pair.round(), "join"}, new String[]{id,"offer"})) {
            try {
                pair.open(bad[0],bad[1],box);
                throw new AssertionError("wrong round or direction");
            } catch (GeneralSecurityException expected) {}
        }
        if (args.length > 0) { // Synthetic cross-language fixture via stdin only.
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
            String record = reader.readLine();
            pair = record.startsWith("lab07|") ? new Pairing(record) : Pairing.restore(record);
            if (args[0].equals("connect")) {
                id = reader.readLine();
                Pairing.Join join = pair.join(id, reader.readLine(), "cellular");
                System.out.println(join.box);
                System.out.println(join.device.exportRecord());
                System.out.println(join.device.seal(id,"proof","android"));
                return;
            }
            id = reader.readLine();
            if (!pair.open(id,"offer",reader.readLine()).equals("probe")) throw new AssertionError();
            System.out.println(pair.seal(id,"answer","accepted"));
        }
    }
}
