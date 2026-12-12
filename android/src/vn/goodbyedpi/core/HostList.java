package vn.goodbyedpi.core;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Domain suffix list: an entry matches the domain itself and every subdomain of it. */
public final class HostList {
    private final Set<String> domains = new HashSet<>();

    /** One domain per line; blank lines and lines starting with '#' are ignored. */
    public static HostList parse(String text) {
        HostList list = new HostList();
        for (String line : text.split("\n")) {
            String domain = normalize(line);
            if (!domain.isEmpty() && !domain.startsWith("#")) list.domains.add(domain);
        }
        return list;
    }

    static String normalize(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h;
    }

    public boolean matches(String host) {
        String h = normalize(host);
        while (!h.isEmpty()) {
            if (domains.contains(h)) return true;
            int dot = h.indexOf('.');
            if (dot < 0) return false;
            h = h.substring(dot + 1);
        }
        return false;
    }

    public int size() {
        return domains.size();
    }
}
