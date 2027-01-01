package lab.macpilot;

public final class DirectRecordTest {
    public static void main(String[] args) {
        String alias="skydive.mobile.one";
        String secret="device07|https://example.org|"+"a1".repeat(32)+"|"+"b2".repeat(32);
        String stored=DirectRecord.encode(alias,secret);
        if (!secret.equals(DirectRecord.forAlias(alias,stored))) throw new AssertionError();
        if (DirectRecord.forAlias("skydive.mobile.two",stored)!=null ||
            DirectRecord.forAlias(alias,null)!=null || DirectRecord.forAlias(alias,secret)!=null)
            throw new AssertionError("stale or unbound transport");
        for (String bad : new String[]{secret.replace("device07","lab07"),
                secret.replace("https","http"),secret+"|extra"}) {
            try {
                DirectRecord.encode(alias,bad);
                throw new AssertionError("accepted malformed record");
            } catch (IllegalArgumentException expected) {}
        }
    }
}
