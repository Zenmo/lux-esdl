package energy.lux.esdl.core.loader;

import energy.lux.esdl.core.iterator.GridConnectionAssetIterator;
import energy.lux.esdl.core.loader.profile.ProfilePointerRegistry;
import esdl.Asset;
import esdl.EConnection;
import esdl.EVChargingStation;
import esdl.OutPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import energy.lux.engine.EnergyModel;
import energy.lux.loader.EnergyAssetCreator;
import energy.lux.engine.gridconnections.GCHouse;
import energy.lux.engine.gridconnections.GridConnection;
import energy.lux.engine.GridNode;
import energy.lux.engine.managementclasses.assetmanagements.chargingmanagements.I_ChargingManagement;
import energy.lux.engine.managementclasses.assetmanagements.batterymanagements.I_BatteryManagement;
import energy.lux.engine.managementclasses.assetmanagements.chargingmanagements.J_ChargingManagementExternalSetpoint;
import energy.lux.engine.managementclasses.assetmanagements.batterymanagements.J_BatteryManagementExternalSetpoint;
import energy.lux.engine.managementclasses.assetmanagements.heatingmanagements.J_HeatingManagementISIE;
import energy.lux.engine.energyassets.J_EAConversionHeatPump;
import energy.lux.engine.energyassets.J_EAProfile;
import energy.lux.engine.energyassets.J_EAStorageHeat;
import energy.lux.engine.optionlists.OL_AmbientTempType;
import energy.lux.engine.dataclasses.J_HeatingPreferences;
import energy.lux.engine.optionlists.OL_EnergyAssetType;
import energy.lux.engine.optionlists.OL_GridConnectionHeatingType;
import energy.lux.engine.actors.ConnectionOwner;


public class GridConnectionLoader {
    // Temporary: the LUX loader sizes the heat assets.
    private static final EnergyAssetCreator assetCreator = new EnergyAssetCreator();

    private static final Logger logger = LoggerFactory.getLogger(GridConnectionLoader.class);

    /**
     * Margin on top of the sized buffer. The sizing uses the heat pump output as it stands at
     * load time, but that output is its input capacity times a COP that falls as the outside
     * air gets colder, and space heating competes for the same output. The sizing barely moves
     * with it, since the worst draw lasts half an hour and so a kW less output costs half a kWh
     * of buffer, but the margin keeps a cold winter draw off the RuntimeException that
     * manageHotWaterHeatBuffer throws when the buffer runs dry.
     */
    private static final double bufferSafetyFactor = 1.25;

    private static final double joulesPerKilowattHour = 3.6e6;

    public static GridConnection loadGridConnection(
            EConnection eConnection,
            EnergyModel energyModel,
            GridNode parentGridNode,
            ProfilePointerRegistry profilePointerRegistry
    ) {
        var gridConnection = instantiateGridConnection(eConnection, energyModel, parentGridNode);
        loadBuilding(eConnection, energyModel, gridConnection, profilePointerRegistry);

        var gcSwitch = new GridConnectionAssetIterator(gridConnection, energyModel, eConnection, profilePointerRegistry);
        loadAssetsOfGridConnection(eConnection, gcSwitch);
        setDrivewayOfHouse(gridConnection);
        checkHeatingAsset(eConnection, energyModel, gridConnection);
        addHotWaterBuffer(energyModel, gridConnection);
        addCustomAssetManagements(eConnection, energyModel, gridConnection);
        activateV2G(eConnection, gridConnection);
        return gridConnection;
    }

    /**
     * The EVs and charge points of LUX are V2G capable by default; what switches V2G on is the
     * charging management, and only the external setpoint one that the aggregator steers can.
     * A house whose charge point states V2G without a dynamic contract keeps charging only.
     */
    private static void activateV2G(EConnection eConnection, GridConnection luxGridConnection) {
        if (!statesV2G(eConnection)) {
            return;
        }
        if (luxGridConnection.f_getChargingManagement() instanceof J_ChargingManagementExternalSetpoint chargingManagement) {
            chargingManagement.setV2GActive(true);
            return;
        }
        logger.warn(
                "The charge point of grid connection {} states V2G, but the house has no dynamic contract, so its EV only charges",
                eConnection.getName()
        );
    }

    private static boolean statesV2G(EConnection eConnection) {
        var building = eConnection.getContainingBuilding();
        if (building == null) {
            return false;
        }
        for (Asset asset : building.getAsset()) {
            if (asset instanceof EVChargingStation chargingStation && ChargePointSettings.read(chargingStation).statesV2G()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The assets of a house are the assets its building contains.
     * <p>
     * Following the ports out of the EConnection would be the more natural way to find them,
     * but the congestion scenario files leave every EConnection OutPort unconnected, so there
     * is no path from a grid connection to its own phase grids. That is deliberate on the side
     * that produces the files, so discovery is based on containment instead.
     */
    private static void loadAssetsOfGridConnection(EConnection eConnection, GridConnectionAssetIterator gcSwitch) {
        var building = eConnection.getContainingBuilding();
        if (building == null) {
            logger.warn(
                    "Grid connection {} is not contained in a building, falling back to following its ports",
                    eConnection.getId()
            );
            loadAssetsBehindPorts(eConnection, gcSwitch);
            return;
        }

        for (Asset asset : building.getAsset()) {
            gcSwitch.doSwitch(asset);
        }
    }

    private static void loadAssetsBehindPorts(EConnection eConnection, GridConnectionAssetIterator gcSwitch) {
        for (var port : eConnection.getPort()) {
            // skip InPort because that leaves the grid connection
            if (port instanceof OutPort outPort) {
                gcSwitch.doSwitch(outPort);
            }
        }
    }

    private static GridConnection instantiateGridConnection(
            EConnection eConnection, EnergyModel energyModel, GridNode parentGridNode
    ) {
        var gridConnection = addGridConnectionOfType(eConnection, energyModel);
        gridConnection.energyModel = energyModel;
        gridConnection.onCreate();
        gridConnection.p_gridConnectionID = eConnection.getId();
        gridConnection.p_parentNodeElectricID = parentGridNode.p_gridNodeID;
        ConnectionOwner owner = energyModel.add_pop_connectionOwners();
        owner.energyModel = energyModel;
        owner.onCreate();
        String ownerID = gridConnection.p_gridConnectionID + " owner";
        gridConnection.p_ownerID = ownerID;
        owner.p_actorID = ownerID;
        owner.p_detailedCompany = true;
        return gridConnection;
    }

    private static GridConnection addGridConnectionOfType(EConnection eConnection, EnergyModel energyModel) {
        if (isHouse(eConnection)) {
            return energyModel.add_Houses();
        }
        logger.warn("Grid connection {} is not recognized as a house, loading it as a generic grid connection", eConnection.getName());
        return energyModel.add_pop_gridConnections();
    }

    /**
     * The ESDL does not say whether a house has its own driveway. A house with an EV in the ESDL
     * charges it at home, so it is assumed to park on its own driveway. LUX uses p_eigenOprit to
     * decide which cars the household private parking sliders act on.
     */
    private static void setDrivewayOfHouse(GridConnection gridConnection) {
        if (gridConnection instanceof GCHouse house && !house.c_electricVehicles.isEmpty()) {
            house.p_eigenOprit = true;
        }
    }

    /**
     * The ESDL has no field that says what kind of grid connection an EConnection is. The files
     * made so far only hold houses, and they name every connection "ConnectionHome...", so the
     * name is the only hint there is for now.
     */
    private static boolean isHouse(EConnection eConnection) {
        var name = eConnection.getName();
        return name != null && name.toLowerCase().contains("home");
    }

    private static void loadBuilding(
            EConnection eConnection,
            EnergyModel energyModel,
            GridConnection luxGridConnection,
            ProfilePointerRegistry profilePointerRegistry
    ) {
        var building = eConnection.getContainingBuilding();
        if (building != null) {
            new BuildingThermalLoader(energyModel, profilePointerRegistry)
                    .loadBuilding(building, luxGridConnection);
        }
        // It seems valid to have a grid connection without a building, no warning necessary.
    }

    /**
     * Whether the aggregator on the parent GridNode manages the assets of this house. The ESDL
     * has no field for the contract, so the decorator writes it into the description.
     */
    public static boolean hasDynamicContract(EConnection eConnection) {
        var description = eConnection.getDescription();
        return description != null && description.contains("dynamic_contract"); // TODO: Make this check more robust?
    }

    private static void addCustomAssetManagements(EConnection eConnection, EnergyModel energyModel, GridConnection luxGridConnection) {
        // Heating already has its management: houses with a heat pump get J_HeatingManagementISIE, planned by the
        // aggregator only with a dynamic contract.
        // For other assets houses with a dynamic contract have their assets managed by the aggregator on the parent GridNode
        // Houses without a dynamic contract have the default SIMPLE charging & SELF CONSUMPTION battery algorithms.
        if (hasDynamicContract(eConnection)) {
            I_ChargingManagement chargingManagement = new J_ChargingManagementExternalSetpoint(luxGridConnection, energyModel.p_timeParameters);
            luxGridConnection.f_setChargingManagement(chargingManagement);
            I_BatteryManagement batteryManagement = new J_BatteryManagementExternalSetpoint(luxGridConnection, energyModel.p_timeParameters);
            luxGridConnection.f_setBatteryManagement(batteryManagement);
        }
    }

    /**
     * Give the house a hot water cylinder.
     * <p>
     * The ESDL states no buffer, and without one J_HeatingManagementPIcontrol has to meet every
     * tap draw from the heat pump in the timestep it falls in. The draws are far peakier than
     * any domestic heat source: Home102_1 asks 39 kW of a 2 kW heat pump, so the balance comes
     * up short and the run pauses. A real house of that kind has a cylinder, which is what
     * p_heatBuffer models, and the PI control already knows how to charge and discharge one.
     * <p>
     * Only houses with an electric heat pump on J_HeatingManagementPIcontrol get a buffer, the
     * only management here proven to drive one. Houses that fell back to a gas burner keep the
     * management f_addHeatAsset chose for them and are left alone. Houses on
     * J_HeatingManagementISIE have the buffers of the ESDL already.
     */
    private static void addHotWaterBuffer(EnergyModel energyModel, GridConnection luxGridConnection) {
        if (luxGridConnection.f_getHeatingManagement() instanceof J_HeatingManagementISIE) {
            return;
        }

        var hotWaterAsset = luxGridConnection.p_DHWAsset;
        if (hotWaterAsset == null) {
            // The PI control refuses a buffer that has no hot water demand to hold water for.
            return;
        }

        if (luxGridConnection.c_heatingAssets.size() != 1
                || !(luxGridConnection.c_heatingAssets.get(0) instanceof J_EAConversionHeatPump heatPump)) {
            return;
        }

        var storedEnergy_kWh = shortfallAgainstHeatingPower_kWh(hotWaterAsset, heatPump.getOutputCapacity_kW());
        if (storedEnergy_kWh <= 0) {
            // The heat pump keeps up with every draw on its own, so a buffer would do nothing.
            return;
        }

        var capacity_kWh = storedEnergy_kWh * bufferSafetyFactor;
        // The buffer carries the whole draw whenever the heat pump is already at its output, so
        // rate it for the peak. f_updateFlexAssetFlows takes the flow as a fraction of this.
        var power_kW = hotWaterAsset.getPeakConsumptionPower_kW();

        createHotWaterBuffer(energyModel, luxGridConnection, power_kW, capacity_kWh);

        logger.debug(
                "Hot water buffer of {} kWh at {} kW for grid connection {}, heat pump delivers {} kW",
                capacity_kWh, power_kW, luxGridConnection.p_gridConnectionID, heatPump.getOutputCapacity_kW()
        );
    }

    /**
     * The buffer starts at its maximum temperature, so all of the capacity it is sized for is
     * there from the first timestep. f_addStorage would have started it half way up its
     * temperature band, which costs twice the tank for the same usable energy, so this builds
     * the asset directly rather than going through the loader. The two are otherwise the same:
     * f_addStorage adds no management to a heat buffer, and registering the asset with the grid
     * connection is what the constructor does anyway.
     * <p>
     * The initial temperature is also the one storeStatesAndReset returns to, so a rapid run
     * starts from a full buffer as well.
     */
    private static void createHotWaterBuffer(
            EnergyModel energyModel,
            GridConnection luxGridConnection,
            double power_kW,
            double capacity_kWh
    ) {
        var averagesData = energyModel.avgc_data;
        var minTemperature_degC = averagesData.avgMinHeatBufferTemperature_degC();
        var maxTemperature_degC = averagesData.avgMaxHeatBufferTemperature_degC();

        // No losses yet, the same as f_addStorage: the loss factor of a cylinder depends on
        // where it stands, which the ESDL does not say.
        var lossFactor_WpK = 0.0;
        var heatCapacity_JpK = capacity_kWh * joulesPerKilowattHour / (maxTemperature_degC - minTemperature_degC);

        new J_EAStorageHeat(
                luxGridConnection,
                OL_EnergyAssetType.STORAGE_HEAT,
                power_kW,
                lossFactor_WpK,
                energyModel.p_timeParameters,
                maxTemperature_degC,
                minTemperature_degC,
                maxTemperature_degC,
                maxTemperature_degC,
                heatCapacity_JpK,
                OL_AmbientTempType.AMBIENT_AIR
        );
    }

    /**
     * @return the most heat the buffer ever has to have standing by, in kWh.
     * <p>
     * Walks the hot water profile keeping a running shortfall: every timestep the draw asks for
     * more than the heat pump can make, the difference has to come out of the buffer, and every
     * timestep it asks for less, the heat pump puts the difference back. The largest the
     * shortfall ever gets is the amount the buffer has to be holding when that draw starts, so
     * that manageHotWaterHeatBuffer never finds itself empty.
     */
    private static double shortfallAgainstHeatingPower_kWh(J_EAProfile hotWaterAsset, double heatingPower_kW) {
        var profilePointer = hotWaterAsset.getProfilePointer();
        var stepHours = profilePointer.getDataTimeStep_h();
        var toKilowatt = hotWaterAsset.getProfileUnitScaler_fr() * hotWaterAsset.getProfileScaling_fr();

        var shortfall_kWh = 0.0;
        var worstShortfall_kWh = 0.0;
        for (double value : profilePointer.getAllValues()) {
            var demand_kW = value * toKilowatt;
            shortfall_kWh = Math.max(0, shortfall_kWh + (demand_kW - heatingPower_kW) * stepHours);
            worstShortfall_kWh = Math.max(worstShortfall_kWh, shortfall_kWh);
        }
        return worstShortfall_kWh;
    }

    private static void checkHeatingAsset(EConnection eConnection, EnergyModel energyModel, GridConnection luxGridConnection) {
        // Some houses, like beca94a3-5a38-4a62-ad76-43c7948f9fc7 in BU31_veelflex.esdl, have no heating asset.
        // We give these houses a gas burner, unless a heat grid heats them: they then have no heat demand either.
        if (luxGridConnection.c_heatingAssets.isEmpty() && !DistrictHeating.heatsTheHousesOf(eConnection)) {
            double outputPower_kW = 10;
            assetCreator.f_addHeatAsset(luxGridConnection, OL_GridConnectionHeatingType.GAS_BURNER, outputPower_kW, energyModel, energyModel.avgc_data);
            luxGridConnection.f_addHeatManagement(OL_GridConnectionHeatingType.GAS_BURNER, false, new J_HeatingPreferences());
        }
    }
}
