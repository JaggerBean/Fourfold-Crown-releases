package table;

import forge.card.CardRules;
import forge.card.MagicColor;
import forge.deck.DeckFormat;
import forge.item.PaperCard;
import forge.model.FModel;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Lists every card with what a deck check needs, one per line: plain name, name, type, mana value, color identity, how many a deck may hold, flags, partners,
 * and the usual name when this is another one for the same card.
 * Flags: L can lead a deck, B is banned in Commander. For brackets: G game changer, F fast mana, D denies everyone's lands, T takes an extra turn. Run while building: java table.Index RULES_DIR
 */
public final class Index {
    /** Lower case without accents, punctuation or a second face, so small differences in spelling don't matter. */
    static String plain(String name) {
        String front = java.text.Normalizer.normalize(name.split(" // ")[0].toLowerCase(Locale.ROOT).replace("æ", "ae"), java.text.Normalizer.Form.NFD);
        return front.replaceAll("[^a-z0-9]", "");
    }

    public static void main(String[] args) throws Exception {
        String home = new File(args[0]).getAbsolutePath().replace(File.separatorChar, '/') + "/";
        PrintStream screen = System.out;
        Table.prepare(home, false);
        FModel.getMagicDb().ensureAllCardsLoaded();
        Set<String> banned = new HashSet<>();
        for (String line : Files.readAllLines(Path.of(home, "res/formats/Casual/Commander.txt"), StandardCharsets.UTF_8))
            if (line.startsWith("Banned:")) for (String name : line.substring(7).split(";")) banned.add(name.trim());
        // What counts toward a deck's bracket changes a few times a year, so it has a file of its own.
        Map<String, Set<String>> counts = new HashMap<>();
        for (String line : Files.readAllLines(Path.of(home, "brackets.txt"), StandardCharsets.UTF_8)) if (!line.startsWith("#") && line.contains(":")) {
            Set<String> those = new HashSet<>();
            for (String name : line.substring(line.indexOf(':') + 1).split(";")) those.add(plain(name));
            counts.put(line.substring(0, line.indexOf(':')), those);
        }
        for (var those : counts.values()) for (String name : those) if (FModel.getMagicDb().getCommonCards().getUniqueCards().stream().noneMatch(c -> plain(c.getName()).equals(name))) screen.println("Not a card Forge knows: " + name);
        banned.removeIf(name -> counts.get("Unbanned").contains(plain(name)));
        var kind = CardRules.class.getDeclaredField("partnerType");
        kind.setAccessible(true);
        // A card's own name always wins over another card that is sometimes printed under it.
        TreeMap<String, String> rows = new TreeMap<>(), others = new TreeMap<>();
        Map<CardRules, Set<String>> names = new HashMap<>();
        for (PaperCard card : FModel.getMagicDb().getCommonCards().getAllCards()) names.computeIfAbsent(card.getRules(), k -> new TreeSet<>()).addAll(card.getAllSearchableNames());
        for (PaperCard card : FModel.getMagicDb().getCommonCards().getUniqueCards()) {
            // Arena's rebalanced copies are never played at a real table.
            if (card.getName().startsWith("A-")) continue;
            CardRules r = card.getRules();
            StringBuilder colors = new StringBuilder();
            for (String c : new String[]{"W", "U", "B", "R", "G"}) if (r.getColorIdentity().hasAnyColor(MagicColor.fromName(c))) colors.append(c);
            Integer limit = DeckFormat.canHaveAnyNumberOf(card) ? Integer.valueOf(0) : DeckFormat.canHaveSpecificNumberInDeck(card);
            StringJoiner partners = new StringJoiner(";");
            if (r.hasKeyword("Partner")) partners.add("any");
            if (r.getPartnerWith() != null && !r.getPartnerWith().isEmpty()) partners.add("with " + r.getPartnerWith());
            Object type = kind.get(r);
            if (type != null && !type.toString().isEmpty()) partners.add("type " + type);
            if (r.hasKeyword("Choose a Background")) partners.add("wants background");
            if (r.canBeBackground()) partners.add("background");
            if (r.isDoctor()) partners.add("doctor");
            if (r.hasKeyword("Doctor's companion")) partners.add("companion");
            String flags = (r.canBeCommander() || r.canBeBackground() ? "L" : "") + (banned.contains(card.getName()) ? "B" : "");
            for (String[] f : new String[][]{{"Game changers", "G"}, {"Fast mana", "F"}, {"Land denial", "D"}, {"Extra turns", "T"}}) if (counts.get(f[0]).contains(plain(card.getName()))) flags += f[1];
            // Some printings carry another name, which counts too.
            Set<String> called = new LinkedHashSet<>(List.of(card.getName()));
            called.addAll(names.getOrDefault(r, Set.of()));
            for (String name : called) if (!plain(name).isEmpty()) (name.equals(card.getName()) ? rows : others).putIfAbsent(plain(name), String.join("\t", plain(name), name.split(" // ")[0].equals(card.getName()) ? card.getName() : name, r.getType().toString(), Integer.toString(Math.max(0, r.getManaCost().getCMC())), colors, limit == null ? "1" : limit.toString(), flags, partners.toString(), plain(name).equals(plain(card.getName())) ? "" : card.getName()));
        }
        others.forEach(rows::putIfAbsent);
        Files.write(Path.of(home, "cards.tsv"), String.join("\n", rows.values()).getBytes(StandardCharsets.UTF_8));
        screen.println(rows.size() + " cards listed");
        System.exit(0);
    }
}
