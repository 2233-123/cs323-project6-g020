package impl;

import impl.Ir.Ty;
import impl.Ir.Value;

/**
 * An expression result. {@code addr} tells whether the value is the address of
 * an object of type {@code ty} or the object itself.
 */
final class Val {
    final Value v;
    final Ty ty;
    final boolean addr;

    Val(Value v, Ty ty, boolean addr) {
        this.v = v;
        this.ty = ty;
        this.addr = addr;
    }
}
