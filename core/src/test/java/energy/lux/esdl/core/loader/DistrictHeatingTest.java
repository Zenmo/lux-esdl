package energy.lux.esdl.core.loader;

import energy.lux.esdl.core.EsdlException;
import esdl.EConnection;
import esdl.EsdlFactory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DistrictHeatingTest {
    private static final EsdlFactory factory = EsdlFactory.eINSTANCE;

    @Test
    public void theMeasureSaysAHeatGridHeatsTheHouses() {
        assertThat(DistrictHeating.heatsTheHousesOf(connectionInFileWithMeasure("True"))).isTrue();
        assertThat(DistrictHeating.heatsTheHousesOf(connectionInFileWithMeasure("False"))).isFalse();
    }

    @Test
    public void withoutTheMeasureTheHousesAreNotDistrictHeated() {
        assertThat(DistrictHeating.heatsTheHousesOf(connectionInFileWithMeasure(null, "congestion_management_active", "True"))).isFalse();
        assertThat(DistrictHeating.heatsTheHousesOf(factory.createEConnection())).isFalse();
    }

    @Test
    public void aDescriptionThatIsNotTrueOrFalseIsRefused() {
        var connection = connectionInFileWithMeasure("yes");

        assertThatThrownBy(() -> DistrictHeating.heatsTheHousesOf(connection)).isInstanceOf(EsdlException.class);
    }

    private static EConnection connectionInFileWithMeasure(String description) {
        return connectionInFileWithMeasure(description, DistrictHeating.measureName, description);
    }

    // An EConnection in a building in the area of an energy system with one measure.
    private static EConnection connectionInFileWithMeasure(String unused, String measureName, String description) {
        var energySystem = factory.createEnergySystem();
        var measures = factory.createMeasures();
        var measure = factory.createMeasure();
        measure.setName(measureName);
        measure.setDescription(description);
        measures.getMeasure().add(measure);
        energySystem.setMeasures(measures);

        var instance = factory.createInstance();
        var area = factory.createArea();
        var building = factory.createBuilding();
        var connection = factory.createEConnection();
        building.getAsset().add(connection);
        area.getAsset().add(building);
        instance.setArea(area);
        energySystem.getInstance().add(instance);
        return connection;
    }
}
