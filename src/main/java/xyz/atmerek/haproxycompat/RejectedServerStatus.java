package xyz.atmerek.haproxycompat;

import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.status.ServerStatus;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Optional;

public final class RejectedServerStatus {

    private static final int DESCRIPTION_INDEX = 0;
    private static final int VERSION_INDEX = 2;
    private static final String VERSION_NAME = "Proxy required";
    private static final int UNMATCHABLE_PROTOCOL = -1;

    private static final RecordComponent[] COMPONENTS = ServerStatus.class.getRecordComponents();
    private static final Constructor<ServerStatus> CONSTRUCTOR = findCanonicalConstructor();

    private RejectedServerStatus() {
    }

    public static ServerStatus create(final String reason) {
        final Object[] arguments = new Object[COMPONENTS.length];
        for (int i = 0; i < COMPONENTS.length; i++) {
            arguments[i] = createEmptyValue(COMPONENTS[i]);
        }
        arguments[DESCRIPTION_INDEX] = Component.literal(reason);
        arguments[VERSION_INDEX] = Optional.of(new ServerStatus.Version(VERSION_NAME, UNMATCHABLE_PROTOCOL));
        try {
            return CONSTRUCTOR.newInstance(arguments);
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot build the rejected status response", e);
        }
    }

    private static Constructor<ServerStatus> findCanonicalConstructor() {
        final Class<?>[] types = Arrays.stream(COMPONENTS).map(RecordComponent::getType).toArray(Class<?>[]::new);
        try {
            return ServerStatus.class.getDeclaredConstructor(types);
        } catch (final NoSuchMethodException e) {
            throw new IllegalStateException("ServerStatus has no canonical constructor", e);
        }
    }

    private static Object createEmptyValue(final RecordComponent component) {
        final Class<?> type = component.getType();
        if (type == Optional.class) {
            return Optional.empty();
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == Component.class) {
            return Component.empty();
        }
        throw new IllegalStateException("Unsupported ServerStatus component: " + component);
    }
}
