package energy.lux.esdl.core.export;

import esdl.Area;
import esdl.EConnection;
import esdl.EnergySystem;
import esdl.EsdlFactory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class ScenarioExportTest {
    private static final EsdlFactory factory = EsdlFactory.eINSTANCE;

    @Test
    public void theFirstFullyEquippedHouseIsExported() {
        var area = factory.createArea();
        house(area, "pv only", "dynamic_contract", false);
        var expected = house(area, "first full", "dynamic_contract", true);
        house(area, "second full", "dynamic_contract", true);

        assertThat(ScenarioExport.chooseExportHouse(energySystemWith(area))).isSameAs(expected);
    }

    @Test
    public void aHouseWithAFixedContractIsSkipped() {
        var area = factory.createArea();
        house(area, "fixed", "fixed_contract", true);
        var expected = house(area, "dynamic", "dynamic_contract", true);

        assertThat(ScenarioExport.chooseExportHouse(energySystemWith(area))).isSameAs(expected);
    }

    @Test
    public void aDynamicHouseWithFewerAssetsBeatsAFullyEquippedFixedOne() {
        var area = factory.createArea();
        house(area, "fixed", "fixed_contract", true);
        var expected = house(area, "dynamic", "dynamic_contract", false);

        assertThat(ScenarioExport.chooseExportHouse(energySystemWith(area))).isSameAs(expected);
    }

    @Test
    public void withoutDynamicContractsEveryHouseCounts() {
        var area = factory.createArea();
        house(area, "pv only", "fixed_contract", false);
        var expected = house(area, "full", "fixed_contract", true);

        assertThat(ScenarioExport.chooseExportHouse(energySystemWith(area))).isSameAs(expected);
    }

    private static EnergySystem energySystemWith(Area area) {
        var energySystem = factory.createEnergySystem();
        var instance = factory.createInstance();
        instance.setArea(area);
        energySystem.getInstance().add(instance);
        return energySystem;
    }

    // A building with a connection and PV, and when full also a heat pump, a charge point and a battery.
    private static EConnection house(Area area, String name, String contract, boolean full) {
        var building = factory.createBuilding();
        building.setName(name);
        var connection = factory.createEConnection();
        connection.setId(name);
        connection.setDescription(contract);
        building.getAsset().add(connection);
        building.getAsset().add(factory.createPVInstallation());
        if (full) {
            building.getAsset().add(factory.createHeatPump());
            building.getAsset().add(factory.createEVChargingStation());
            building.getAsset().add(factory.createBattery());
        }
        area.getAsset().add(building);
        return connection;
    }
}
