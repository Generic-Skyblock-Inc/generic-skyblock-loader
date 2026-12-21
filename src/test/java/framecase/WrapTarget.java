package framecase;
public class WrapTarget {
    Screen screen = new Screen();
    public void render(int tick) {
        if (tick > 0) screen.draw(tick);
    }
}
