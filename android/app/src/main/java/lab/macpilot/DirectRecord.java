package lab.macpilot;

/** Bind transport credentials to the pairing that authenticated their delivery. */
final class DirectRecord {
    static String encode(String alias,String record) {
        if (alias==null || !alias.matches("[a-zA-Z0-9._-]{1,128}") || record==null)
            throw new IllegalArgumentException();
        return alias+"\n"+Pairing.restore(record).exportRecord();
    }

    static String forAlias(String alias,String stored) {
        if (alias==null || stored==null || !stored.startsWith(alias+"\n")) return null;
        String record=stored.substring(alias.length()+1);
        return encode(alias,record).equals(stored) ? record : null;
    }
}
