package framecase.mixin;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import framecase.Screen;
import framecase.WrapTarget;
import org.spongepowered.asm.mixin.Mixin;
@Mixin(WrapTarget.class)
abstract class WrapTargetMixin {
    @WrapMethod(method = "render")
    private void demo$render(int tick, Operation<Void> original) {
        Screen.CALLS.add("gsm");
        original.call(tick);
    }
}
