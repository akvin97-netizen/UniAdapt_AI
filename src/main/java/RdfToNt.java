import java.io.FileOutputStream;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;

public class RdfToNt {

    public static void main(String[] args) throws Exception {

        Model model = ModelFactory.createDefaultModel();

        model.read(args[0]);

        try (FileOutputStream out = new FileOutputStream(args[1])) {
            model.write(out, "N-TRIPLE");
        }

        System.out.println("Conversion finished.");
    }
}