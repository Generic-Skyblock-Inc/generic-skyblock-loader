package framecase;
import java.util.ArrayList;
import java.util.List;
public class Screen {
    public static final List<String> CALLS = new ArrayList<>();
    public void draw(int tick) {
        CALLS.add("draw " + tick);
    }
}
