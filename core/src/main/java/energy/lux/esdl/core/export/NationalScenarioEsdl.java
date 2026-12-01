package energy.lux.esdl.core.export;

import energy.lux.esdl.core.EsdlException;
import energy.lux.esdl.core.loader.marketfeedback.RepresentedArchetype;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One ESDL of a national scenario: an archetype in a pocket, with or without district heating. Its file name states
 * all of it, as ISIE/Scenarios/National Scenario/generate_pockets.py writes it: pocket1_km_hoog_tou_arch1.esdl for the
 * houses without district heating, pocket1_km_hoog_tou_arch1wDH.esdl for those with it.
 * <p>
 * The ESDLs of the ISIE model comparison (scenario 13 to 30, one archetype neighbourhood of pocket 1 each) are named
 * the other way round, scenario key first: km_hoog_tou_pocket1_archetype4.esdl.
 * <p>
 * The name of the results is the file name without .esdl, whichever of the two it follows.
 */
record NationalScenarioEsdl(Path file, int pocket, String scenarioKey, int archetype, boolean districtHeating) {
    private static final List<Pattern> fileNamePatterns = List.of(
            Pattern.compile("pocket(?<pocket>\\d+)_(?<key>.+)_arch(?<archetype>\\d+)(?<dh>wDH)?\\.esdl"),
            Pattern.compile("(?<key>.+)_pocket(?<pocket>\\d+)_archetype(?<archetype>\\d+)(?<dh>wDH)?\\.esdl")
    );
    // The stock family, the adoption level and the price signal, see Scenario's totaal in scenarios-flex-assets.xlsx.
    private static final Pattern scenarioKeyPattern = Pattern.compile("(.+)_(laag|hoog)_(.+)");

    static boolean isNamedAsOne(Path file) {
        return matchFileName(file) != null;
    }

    static NationalScenarioEsdl of(Path file) {
        var matcher = matchFileName(file);
        if (matcher == null) {
            throw new EsdlException(file + " is not named pocket<n>_<scenario key>_arch<a>[wDH].esdl"
                    + " or <scenario key>_pocket<n>_archetype<a>[wDH].esdl");
        }
        return new NationalScenarioEsdl(
                file,
                Integer.parseInt(matcher.group("pocket")),
                matcher.group("key"),
                Integer.parseInt(matcher.group("archetype")),
                matcher.group("dh") != null
        );
    }

    private static Matcher matchFileName(Path file) {
        var fileName = file.getFileName().toString();
        for (var pattern : fileNamePatterns) {
            var matcher = pattern.matcher(fileName);
            if (matcher.matches()) {
                return matcher;
            }
        }
        return null;
    }

    String name() {
        var fileName = file.getFileName().toString();
        return fileName.substring(0, fileName.length() - ".esdl".length());
    }

    /** The archetype as the file name states it, for example 1 or 1wDH. */
    String label() {
        return archetype + (districtHeating ? "wDH" : "");
    }

    /** The sub-archetype of Pockets_to_archetypes, for example 1woDH or 1wDH. */
    String subArchetype() {
        return archetype + (districtHeating ? "wDH" : "woDH");
    }

    RepresentedArchetype representedArchetype() {
        var matcher = scenarioKeyPattern.matcher(scenarioKey);
        if (!matcher.matches()) {
            throw new EsdlException("Scenario key " + scenarioKey + " names no adoption level");
        }
        // adoptieniveau_prijsprikkels of the scenarios.
        double dynamicContractShare = matcher.group(2).equals("laag") ? 0.3 : 0.8;
        return new RepresentedArchetype(matcher.group(1), pocket, subArchetype(), dynamicContractShare);
    }
}
