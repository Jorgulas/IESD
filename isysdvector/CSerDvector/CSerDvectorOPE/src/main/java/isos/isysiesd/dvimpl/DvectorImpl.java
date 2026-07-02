package isos.isysiesd.dvimpl;

import isos.isysiesd.dvapi.Dvector;
import jakarta.jws.WebService;
import java.util.Arrays;
import java.util.List;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;

@ApplicationScoped
@WebService (
    endpointInterface = "isos.isysiesd.dvapi.Dvector",
    serviceName = "Dvector",
    portName = "DvectorPort"
)
public class DvectorImpl implements Dvector {
    private static final List<Integer> initialVector = Arrays.asList(300, 234, 56, 789);
    private static List<Integer> vector = new ArrayList<>(initialVector);
    private static final int CONST = initialVector.stream().mapToInt(Integer::intValue).sum();
    boolean pair = false; // Aesthetic printing control for invariant check and clients

    @Override
    public int read(int pos) {
        System.out.println("Reading from vector position " + pos);
        return vector.get(pos);
    }

    @Override
    public void write(int pos, int n) {
        System.out.println("Writing to vector in position " + pos + " with " + n);
        vector.set(pos, n);
    }

	@Override
	public String invariantCheck() {
        int sum = vector.stream().mapToInt(Integer::intValue).sum();
        if (sum != CONST)
            vector = new ArrayList<>(initialVector);
        String invCheck = sum == CONST
                ? "Invariante mantido: soma = " + sum
                : "Invariante VIOLADO: soma = " + sum + ", esperado = " + CONST;
        invCheck += pair ? "\n" : "";
        pair = !pair;
        System.out.println(invCheck);
        return invCheck;
	}
}
