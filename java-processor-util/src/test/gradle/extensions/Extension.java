package sample;

import net.msrandom.classextensions.ClassExtension;
import net.msrandom.classextensions.ExtensionInject;

@ClassExtension(Base.class)
class Extension {
    @ExtensionInject public static int answer() { return 42; }
}
