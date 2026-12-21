package framecase.mixin;
import framecase.Base;
import framecase.Target;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
@Mixin(Target.class)
abstract class TargetMixin {
    @Inject(method = "open", at = @At("HEAD"))
    private void demo$open(Base in, CallbackInfoReturnable<Base> cir) {
        if (in != null) in.hashCode();
    }
}
