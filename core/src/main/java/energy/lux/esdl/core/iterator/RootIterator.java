package energy.lux.esdl.core.iterator;

import energy.lux.esdl.core.ESDLReader;
import energy.lux.esdl.core.EsdlException;
import energy.lux.esdl.core.NotImplemented;
import energy.lux.esdl.core.loader.ChargePointSettings;
import energy.lux.esdl.core.loader.marketfeedback.MarketFeedbackWeightsLoader;
import energy.lux.esdl.core.loader.marketfeedback.RepresentedArchetype;
import energy.lux.esdl.core.loader.profile.GlobalProfileLoader;
import energy.lux.esdl.core.loader.profile.ProfilePointerRegistry;
import energy.lux.esdl.core.loader.profile.TimeOfUseTariff;
import energy.lux.esdl.core.loader.profile.Weather;
import energy.lux.esdl.core.loader.pv.PVOrientationScanner;
import energy.lux.esdl.core.loader.pv.PVProfileLoader;
import energy.lux.esdl.core.loader.pv.PVSite;
import com.zenmo.timeseries.untyped.ArrayTimeSeries;
import esdl.*;
import org.eclipse.emf.common.util.TreeIterator;
import org.eclipse.emf.ecore.EObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import energy.lux.engine.EnergyModel;
import energy.lux.engine.J_ProfilePointer;
import energy.lux.engine.managementclasses.aggregatormanagements.aggregatorenergymanagements.J_ISIE_Aggregator_EMS;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import static energy.lux.esdl.core.util.CollectionUtil.single;

/**
 * Transform ESDL EnergySystem to a LUX EnergyModel.
 */
public class RootIterator {
    private static final Logger logger = LoggerFactory.getLogger(RootIterator.class);

    // Called "tou_tariff" until the November 2026 generation; an older file now reads as charging no tariff.
    private static final String timeOfUseTariffMeasureName = "time of use";
    /**
     * The ESDL renamed this measure from spaces to underscores in September 2026 and both
     * spellings are in circulation, so both are accepted. Reading only one of them is not a
     * harmless miss: an unrecognised name is indistinguishable from an absent measure, so a file
     * that switches the measure on would be read as switching it off.
     */
    private static final List<String> localDynamicMeasureNames = List.of(
            "congestion management active",
            "congestion_management_active"
    );
    private static final double localDynamicCongestionFactor_eurpMWhpkW = 1000.0;
    // The 6 A minimum current of a charger, on the one phase EVs charge on and the three they discharge on.
    // The charge minimum is only used when the charge points state none.
    private static final double evMinimumChargePower_kW = 1.4;
    private static final double evMinimumDischargePower_kW = 4.1;
    /**
     * Below this COP the heat pump of a hybrid does not run and the gas burner heats: the aggregator gives it no room in
     * its plan, and a house it does not plan switches the same way. The ESDL states nothing on it. 1.9 since 2026-12-01;
     * before that 3.0, the value of the old forecast.
     */
    static final double hybridHeatPumpCOPSwitch_r = 1.9;
    /**
     * What a house pays on top of the day-ahead price for every kWh it imports; feeding in earns only the price. VAT is
     * the Dutch 21%, also over the energy tax and the time of use tariff: the grid operators' transport tariffs are set
     * without VAT (ACM ontwerpbesluit ACM/UIT/683604 on volume- and time-dependent tariffs says nothing of VAT) and the
     * supplier charges VAT over the whole bill. The energy tax is the 2026 rate of the first bracket for electricity,
     * EUR 0.11085/kWh with VAT, so 0.09161 without. The ESDL states neither.
     */
    private static final double vat_fr = 0.21;
    private static final double energyTax_eurpMWh = 91.61;
    private static final Duration shortestUsableIrradiance = Duration.ofDays(364);

    /**
     * Read the ESDL file and load it into the energy model.
     */
    public static void loadEsdlFileIntoLux(Path esdlFile, EnergyModel energyModel) {
        loadEsdlIntoLux(ESDLReader.readResource(esdlFile.toAbsolutePath().toString()), energyModel);
    }

    public static void loadEsdlIntoLux(
            EnergySystem esdlEnergySystem,
            EnergyModel energyModel
    ) {
        loadEsdlIntoLux(esdlEnergySystem, energyModel, null);
    }

    /**
     * @param representedArchetype the part of the country the ESDL stands for, which sets how much its aggregators
     *                             move the price; null to keep the national constants of the aggregator
     */
    public static void loadEsdlIntoLux(
            EnergySystem esdlEnergySystem,
            EnergyModel energyModel,
            RepresentedArchetype representedArchetype
    ) {
        loadEsdlIntoLux(esdlEnergySystem, energyModel, representedArchetype, null);
    }

    /**
     * @param representedArchetype as above
     * @param startPrice_eurpMWh   the price the aggregators plan on instead of the day-ahead price of the ESDL, one
     *                             value per timestep of the run; null to keep the price of the ESDL. The time of use
     *                             tariff stays that of the ESDL.
     */
    public static void loadEsdlIntoLux(
            EnergySystem esdlEnergySystem,
            EnergyModel energyModel,
            RepresentedArchetype representedArchetype,
            double[] startPrice_eurpMWh
    ) {
        Measures measures = esdlEnergySystem.getMeasures();

        var weather = loadEnvironmentalProfiles(esdlEnergySystem.getEnergySystemInformation(), energyModel);
        loadParties(esdlEnergySystem.getParties(), energyModel);
        var timeOfUseTariffProfile = loadServices(esdlEnergySystem.getServices(), energyModel, readTimeOfUseTariff(measures));
        if (startPrice_eurpMWh != null) {
            new GlobalProfileLoader(energyModel).replaceDayAheadElectricityPricing(startPrice_eurpMWh);
        }

        var instance = single(esdlEnergySystem.getInstance(), Instance.class.getName());

        Area area = instance.getArea();
        if (area == null) {
            throw new EsdlException("No area in energy system");
        }

        // One registry for the whole file so that a profile shared by several grid connections
        // is only handed to the LUX engine once.
        var profilePointerRegistry = new ProfilePointerRegistry(energyModel);

        // Before the traversal, so that loading a PV installation is only a lookup.
        generatePVProfiles(area, profilePointerRegistry, weather);

        AreaIterator.loadArea(area, energyModel, profilePointerRegistry);

        // After the traversal, which is where the aggregators it acts on are created.
        loadLocalDynamicMeasure(measures, energyModel);
        setTimeOfUseTariff(energyModel, timeOfUseTariffProfile);
        setChargePointSettings(area, energyModel);
        setHybridHeatPumpCOPSwitch(energyModel);
        setImportTaxes(energyModel);
        // After the charge point settings, which switch V2G on.
        MarketFeedbackWeightsLoader.setMarketFeedbackWeights(energyModel, representedArchetype);

        verifyNumberOfGridConnections(area, energyModel);
    }

    /**
     * Check that all the grid connections in the ESDL were added.
     */
    private static void verifyNumberOfGridConnections(
            Area area,
            EnergyModel luxEngine
    ) {
        var esdlGridConnectionIds = allEsdlGridConnectionIds(area);
        var luxGridConnectionIds = allLuxGridConnectionIds(luxEngine);

        var uniqueEsdlIds = new HashSet<>(esdlGridConnectionIds);
        if (uniqueEsdlIds.size() != esdlGridConnectionIds.size()) {
            throw new EsdlException("Duplicate grid connection IDs found in ESDL model");
        }

        var uniqueLuxIds = new HashSet<>(luxGridConnectionIds);
        if (uniqueLuxIds.size() != luxGridConnectionIds.size()) {
            throw new EsdlException("Duplicate grid connection IDs found in LUX model");
        }

        var missingGcIds = new HashSet<>(uniqueEsdlIds);
        missingGcIds.removeAll(uniqueLuxIds);
        if (!missingGcIds.isEmpty()) {
            throw new EsdlException(
                    String.format(
                            "%d grid connections were in the ESDL but not created in LUX. ID's: %s",
                            missingGcIds.size(),
                            String.join(", ", missingGcIds)
                    )
            );
        }
    }

    private static List<String> allEsdlGridConnectionIds(Area area) {
        var connectionIds = new ArrayList<String>();
        TreeIterator<EObject> iterator = area.eAllContents();

        while (iterator.hasNext()) {
            EObject eObject = iterator.next();
            if (eObject instanceof EConnection connection) {
                String id = connection.getId();
                if (id != null) {
                    connectionIds.add(id);
                }
            }
        }
        return connectionIds;
    }

    private static List<String> allLuxGridConnectionIds(EnergyModel luxEngine) {
        return luxEngine.c_gridConnections.stream()
                .map(gn -> gn.p_gridConnectionID)
                .toList();
    }

    /**
     * Check that all the grid nodes in the ESDL were added.
     */
    private static void verifyNumberOfGridNodes(
            Area area,
            EnergyModel luxEngine
    ) {
        var esdlGridNodeIds = allEsdlGridNodeIds(area);
        var allLuxGridNodeIds = allLuxGridNodeIds(luxEngine);

        var uniqueEsdlIds = new HashSet<>(esdlGridNodeIds);
        if (uniqueEsdlIds.size() != esdlGridNodeIds.size()) {
            throw new EsdlException("Duplicate grid node IDs found in ESDL model");
        }

        var uniqueLuxIds = new HashSet<>(allLuxGridNodeIds);
        if (uniqueLuxIds.size() != allLuxGridNodeIds.size()) {
            throw new EsdlException("Duplicate grid node IDs found in LUX model");
        }

        var missingGcIds = new HashSet<>(uniqueEsdlIds);
        missingGcIds.removeAll(uniqueLuxIds);
        if (!missingGcIds.isEmpty()) {
            throw new EsdlException(
                    String.format(
                            "%d grid node were in the ESDL but not created in LUX. ID's: %s",
                            missingGcIds.size(),
                            String.join(", ", missingGcIds)
                    )
            );
        }
    }

    private static List<String> allEsdlGridNodeIds(Area area) {
        var nodeIds = new ArrayList<String>();
        TreeIterator<EObject> iterator = area.eAllContents();

        while (iterator.hasNext()) {
            EObject eObject = iterator.next();
            if (eObject instanceof Import importAsset) {
                String id = importAsset.getId();
                if (id != null) {
                    nodeIds.add(id);
                }
            }

            if (eObject instanceof Transformer transformer) {
                String id = transformer.getId();
                if (id != null) {
                    nodeIds.add(id);
                }
            }
        }
        return nodeIds;
    }

    private static List<String> allLuxGridNodeIds(EnergyModel luxEngine) {
        return luxEngine.pop_gridNodes.stream()
                .map(gc -> gc.p_gridNodeID)
                .toList();
    }

    /**
     * Return the weather to model PV production from, empty when the ESDL states none.
     * The outside temperature is registered with the engine on the way through, the irradiance
     * is not: LUX has no use for it beyond the panels.
     */
    private static Weather loadEnvironmentalProfiles(
            EnergySystemInformation info,
            EnergyModel energyModel
    ) {
        if (info == null) return Weather.none();
        EnvironmentalProfiles environmentalProfiles = info.getEnvironmentalProfiles();
        if (environmentalProfiles == null) return Weather.none();

        var profileLoader = new GlobalProfileLoader(energyModel);
        var outsideTemperature_degC = profileLoader.loadOutsideTemperature(environmentalProfiles);
        var globalHorizontalIrradiance_wpm2 = profileLoader.readSolarIrradiance(environmentalProfiles);

        if (environmentalProfiles.getSoilTemperatureProfile() != null) {
            logger.info("Skipping soil temperature profile, not implemented in LUX");
        }

        return new Weather(globalHorizontalIrradiance_wpm2, outsideTemperature_degC);
    }

    /**
     * Model a PV production profile for every orientation the file uses, before any asset is
     * loaded, so that loading a PV installation only has to look one up.
     */
    private static void generatePVProfiles(
            Area area,
            ProfilePointerRegistry profilePointerRegistry,
            Weather weather
    ) {
        var orientations = PVOrientationScanner.scanOrientations(area);
        if (orientations.isEmpty()) {
            return;
        }

        var globalHorizontalIrradiance_wpm2 = weather.globalHorizontalIrradiance_wpm2();
        if (globalHorizontalIrradiance_wpm2 == null) {
            logger.warn(
                    "The ESDL describes PV but states no solar irradiance,"
                            + " falling back to the default PV profiles of LUX"
            );
            return;
        }

        var irradianceDuration = Duration.between(
                Instant.from(globalHorizontalIrradiance_wpm2.getStart()),
                Instant.from(globalHorizontalIrradiance_wpm2.getEnd())
        );
        if (irradianceDuration.compareTo(shortestUsableIrradiance) < 0) {
            throw new EsdlException(
                    "The solar irradiance of the ESDL covers " + irradianceDuration
                            + ", which is less than the year that is simulated."
                            + " LUX repeats a profile that runs out, so the PV production of"
                            + " every season would be modelled on this one stretch of weather."
                            + " Give the ESDL a full year of irradiance,"
                            + " or remove its PV installations."
            );
        }

        PVProfileLoader.generateAndRegister(
                profilePointerRegistry,
                PVSite.readFrom(PVOrientationScanner.findPVInstallations(area)),
                weather,
                orientations
        );
    }

    private static void loadParties(Parties parties, EnergyModel energyModel) {
        if (parties == null) return;
        for (Party party : parties.getParty()) {
            // TODO: handle party (e.g. DSO)
        }
    }

    /**
     * The tariff is charged whenever the ESDL states one. A scenario that charges none states
     * weights of zero rather than leaving the measure out, so there is no switch to read.
     *
     * @return the tariff that this scenario charges on top of the market price,
     *         or null when the ESDL states none.
     */
    private static TimeOfUseTariff readTimeOfUseTariff(Measures measures) {
        if (measures == null) {
            return null;
        }

        var costInformation = findCostInformation(measures, timeOfUseTariffMeasureName);
        if (costInformation == null) {
            logger.info(
                    "The ESDL has no '{}' measure, so no time of use tariff is charged",
                    timeOfUseTariffMeasureName
            );
            return null;
        }

        var tariffProfile = costInformation.getVariableOperationalCosts();
        if (!(tariffProfile instanceof DateTimeProfile dateTimeProfile)) {
            throw new NotImplemented(
                    "Expected the variable operational costs of the time of use tariff to be a"
                            + " DateTimeProfile, found " + tariffProfile
            );
        }

        return TimeOfUseTariff.fromProfile(dateTimeProfile);
    }

    /**
     * LUX has no local dynamic measure of its own, so it is modelled as the congestion factor of
     * the aggregators.
     */
    private static void loadLocalDynamicMeasure(Measures measures, EnergyModel luxEngine) {
        setCongestionFactor(
                luxEngine,
                isLocalDynamicMeasureActive(measures) ? localDynamicCongestionFactor_eurpMWhpkW : 0.0
        );
    }

    private static boolean isLocalDynamicMeasureActive(Measures measures) {
        var measure = measures == null ? null : findFirstMeasure(measures, localDynamicMeasureNames);
        if (measure == null) {
            logger.warn(
                    "The ESDL states none of the measures {}, so the local dynamic measure is read"
                            + " as inactive and the aggregators price no congestion",
                    localDynamicMeasureNames
            );
            return false;
        }
        return Boolean.parseBoolean(measure.getDescription());
    }

    /**
     * The congestion factor is what the aggregator charges for every kW its grid node draws above
     * the deadzone of the transformer. Every grid node has an aggregator of its own, so all of
     * them are set.
     */
    private static void setCongestionFactor(EnergyModel luxEngine, double congestionFactor_eurpMWhpkW) {
        var aggregators = 0;
        for (var energyCoop : luxEngine.pop_energyCoops) {
            if (energyCoop.f_getAggregatorEnergyManagement() instanceof J_ISIE_Aggregator_EMS aggregator) {
                aggregator.setCongestionFactor(congestionFactor_eurpMWhpkW);
                aggregators++;
            }
        }

        logger.info(
                "Set the congestion factor of {} aggregators to {} EUR/MWh/kW",
                aggregators,
                congestionFactor_eurpMWhpkW
        );
    }

    /**
     * The aggregator plans every EV with one minimum charge power and one V2G floor, so the charge
     * points have to agree on them. The charge minimum falls back to {@link #evMinimumChargePower_kW}
     * when no charge point states one. The ESDL states no discharge minimum, so that one is always
     * {@link #evMinimumDischargePower_kW}.
     */
    private static void setChargePointSettings(Area area, EnergyModel luxEngine) {
        var allSettings = ChargePointSettings.readAll(area);

        var statedChargePower_kW = agreedSetting(allSettings, ChargePointSettings::minimumChargePower_kW, "minimum charge power");
        var chargePower_kW = statedChargePower_kW == null ? evMinimumChargePower_kW : statedChargePower_kW;
        var v2gMinimumStateOfCharge_fr = agreedSetting(allSettings, ChargePointSettings::v2gMinimumStateOfCharge_fr, "V2G minimum state of charge");

        var aggregators = 0;
        for (var energyCoop : luxEngine.pop_energyCoops) {
            if (energyCoop.f_getAggregatorEnergyManagement() instanceof J_ISIE_Aggregator_EMS aggregator) {
                aggregator.setEVMinimumPowers(chargePower_kW, evMinimumDischargePower_kW);
                if (v2gMinimumStateOfCharge_fr != null) {
                    aggregator.setV2GMinimumStateOfCharge_fr(v2gMinimumStateOfCharge_fr);
                }
                aggregators++;
            }
        }

        logger.info(
                "Set the EVs of {} aggregators to minimum {} kW charging and {} kW discharging, V2G floor {}",
                aggregators,
                chargePower_kW,
                evMinimumDischargePower_kW,
                v2gMinimumStateOfCharge_fr == null ? "not stated" : v2gMinimumStateOfCharge_fr
        );
    }

    /**
     * @return the value all charge points that state the setting agree on, or null when none states it.
     */
    private static Double agreedSetting(
            List<ChargePointSettings> allSettings,
            Function<ChargePointSettings, Double> setting,
            String settingName
    ) {
        var values = allSettings.stream()
                .map(setting)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (values.size() > 1) {
            throw new EsdlException(String.format(
                    "The charge points state different values for the %s, %s, but LUX plans every EV with one",
                    settingName,
                    values
            ));
        }
        return values.isEmpty() ? null : values.iterator().next();
    }

    private static void setHybridHeatPumpCOPSwitch(EnergyModel luxEngine) {
        var aggregators = 0;
        for (var energyCoop : luxEngine.pop_energyCoops) {
            if (energyCoop.f_getAggregatorEnergyManagement() instanceof J_ISIE_Aggregator_EMS aggregator) {
                aggregator.setHybridHeatPumpCOPSwitch(hybridHeatPumpCOPSwitch_r);
                aggregators++;
            }
        }

        logger.info(
                "Set the hybrid heat pump COP switch of {} aggregators to {}",
                aggregators,
                hybridHeatPumpCOPSwitch_r
        );
    }

    private static void setImportTaxes(EnergyModel luxEngine) {
        var aggregators = 0;
        for (var energyCoop : luxEngine.pop_energyCoops) {
            if (energyCoop.f_getAggregatorEnergyManagement() instanceof J_ISIE_Aggregator_EMS aggregator) {
                aggregator.setImportTaxes(vat_fr, energyTax_eurpMWh);
                aggregators++;
            }
        }

        logger.info(
                "Set the import taxes of {} aggregators to {} VAT and {} EUR/MWh energy tax",
                aggregators,
                vat_fr,
                energyTax_eurpMWh
        );
    }

    private static CostInformation findCostInformation(Measures measures, String measureName) {
        var measure = findMeasure(measures, measureName);
        return measure == null ? null : measure.getCostInformation();
    }

    /**
     * @return the first measure carrying any of these names, or null when the ESDL has none of them.
     */
    private static Measure findFirstMeasure(Measures measures, List<String> measureNames) {
        for (String measureName : measureNames) {
            var measure = findMeasure(measures, measureName);
            if (measure != null) {
                return measure;
            }
        }
        return null;
    }

    private static Measure findMeasure(Measures measures, String measureName) {
        for (AbstractMeasure abstractMeasure : measures.getMeasure()) {
            if (abstractMeasure instanceof Measure measure
                    && measureName.equals(measure.getName())) {
                return measure;
            }
        }
        return null;
    }

    /**
     * @return the profile of the time of use tariff, on the timesteps of the day-ahead prices, or null when the ESDL
     *         states no tariff or no prices
     */
    private static J_ProfilePointer loadServices(
            Services services,
            EnergyModel energyModel,
            TimeOfUseTariff timeOfUseTariff
    ) {
        ArrayTimeSeries dayAheadPrices_eurpMWh = null;
        if (services != null) {
            for (Service service : services.getService()) {
                if (service instanceof EnergyMarket energyMarket) {
                    var profileLoader = new GlobalProfileLoader(energyModel);
                    dayAheadPrices_eurpMWh = profileLoader.loadDayAheadElectricityPricing(energyMarket);
                } else {
                    logger.warn("Loading ESDL service type {} not implemented", service.getClass());
                }
            }
        }
        if (timeOfUseTariff == null) {
            return null;
        }
        if (dayAheadPrices_eurpMWh == null) {
            logger.warn("The ESDL states a time of use tariff but no day-ahead prices, so the tariff is not charged");
            return null;
        }
        return new GlobalProfileLoader(energyModel).loadTimeOfUseTariff(timeOfUseTariff, dayAheadPrices_eurpMWh);
    }

    /**
     * Only the ISIE aggregators charge the tariff. The loader steers no other asset on the price, so a house that no
     * aggregator plans does not respond to the tariff either way.
     */
    private static void setTimeOfUseTariff(EnergyModel luxEngine, J_ProfilePointer timeOfUseTariffProfile) {
        if (timeOfUseTariffProfile == null) {
            return;
        }
        var aggregators = 0;
        for (var energyCoop : luxEngine.pop_energyCoops) {
            if (energyCoop.f_getAggregatorEnergyManagement() instanceof J_ISIE_Aggregator_EMS aggregator) {
                aggregator.setTimeOfUseTariff(timeOfUseTariffProfile);
                aggregators++;
            }
        }
        if (aggregators == 0) {
            logger.warn("The ESDL states a time of use tariff, but there is no ISIE aggregator to charge it");
            return;
        }
        logger.info("Set the time of use tariff of {} aggregators", aggregators);
    }
}
