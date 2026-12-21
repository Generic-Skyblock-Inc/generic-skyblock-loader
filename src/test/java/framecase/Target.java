package framecase;
public class Target {
    public Base open(Base in) {
        return in == null ? null : in;
    }
    public Base replace(boolean legacy) {
        return legacy ? new HiddenA() : new HiddenB();
    }
}
