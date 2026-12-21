package framecase.other;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import framecase.Screen;
import framecase.WrapTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
@Mixin(WrapTarget.class)
abstract class OtherWrapMixin {
    @WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lframecase/Screen;draw(I)V"))
    private void other$draw(Screen screen, int tick, Operation<Void> original) {
        Screen.CALLS.add("other");
        original.call(screen, tick);
    }
}
