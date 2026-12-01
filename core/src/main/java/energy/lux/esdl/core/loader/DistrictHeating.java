package energy.lux.esdl.core.loader;

import energy.lux.esdl.core.EsdlException;
import esdl.AbstractMeasure;
import esdl.EnergySystem;
import esdl.Measure;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.util.EcoreUtil;

/**
 * Whether a heat grid heats the houses of the ESDL. The ISIE decorator states it in the measure
 * "district_heating", with description "True" or "False", for the whole file. Such a file has no
 * heating assets or demands: the heat grid, and the gas or electricity that feeds it, are outside
 * the neighbourhood. Its houses then get no heating from LUX either, where houses that state no
 * heating otherwise get the LUX default building model, hot water demand and a gas burner.
 * Without the measure the houses are not district heated.
 */
public final class DistrictHeating {
    public static final String measureName = "district_heating";

    private DistrictHeating() {
    }

    /**
     * @param element any element of the ESDL, which is searched from its root
     */
    public static boolean heatsTheHousesOf(EObject element) {
        if (!(EcoreUtil.getRootContainer(element) instanceof EnergySystem energySystem)
                || energySystem.getMeasures() == null) {
            return false;
        }
        for (AbstractMeasure abstractMeasure : energySystem.getMeasures().getMeasure()) {
            if (abstractMeasure instanceof Measure measure && measureName.equals(measure.getName())) {
                return readDescription(measure);
            }
        }
        return false;
    }

    private static boolean readDescription(Measure measure) {
        var description = measure.getDescription() == null ? "" : measure.getDescription().strip();
        if (description.equalsIgnoreCase("true")) {
            return true;
        }
        if (description.equalsIgnoreCase("false")) {
            return false;
        }
        throw new EsdlException(String.format(
                "The measure %s states %s, but True or False is expected",
                measureName,
                measure.getDescription()
        ));
    }
}
