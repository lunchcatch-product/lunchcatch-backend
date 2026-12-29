package com.lunchcatch.global.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import java.util.Arrays;
import java.util.List;
import net.logstash.logback.stacktrace.ShortenedThrowableConverter;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

/*
 * 운영 로그의 스택에서 예외 메시지를 가린다. 원인 예외와 억제된 예외의 메시지도 가린다.
 * 스택을 만든 뒤에 가리면 길이 제한에 잘린 값을 놓칠 수 있어, 만들기 전에 메시지를 바꾼다.
 * 로그 설정은 스프링 빈보다 먼저 만들어지므로 민감 키를 빈으로 받지 못하고 Environment 에서 직접 읽는다.
 */
public class MaskingThrowableConverter extends ShortenedThrowableConverter {

    private ExceptionMessageMasker masker;

    @Override
    public void start() {
        Environment environment = (Environment) getContext().getObject(Environment.class.getName());
        SensitiveKeysProperties properties = Binder.get(environment != null ? environment : new StandardEnvironment())
                .bindOrCreate(SensitiveKeysProperties.PREFIX, SensitiveKeysProperties.class);
        masker = new ExceptionMessageMasker(new SensitiveKeys(properties));
        super.start();
    }

    @Override
    public String convert(ILoggingEvent event) {
        IThrowableProxy failure = event.getThrowableProxy();
        return failure == null ? super.convert(event) : super.convert(new MaskedLog(masked(failure)));
    }

    private IThrowableProxy masked(IThrowableProxy failure) {
        return failure == null ? null : new MaskedThrowable(failure, maskMessage(failure.getMessage()),
                maskMessage(failure.getOverridingMessage()), masked(failure.getCause()),
                Arrays.stream(failure.getSuppressed()).map(this::masked).toList());
    }

    // 스택은 어차피 이 길이에서 잘리므로 그보다 긴 메시지는 가리기 전에 자른다.
    private String maskMessage(String message) {
        return masker.mask(message == null || message.length() <= getMaxLength()
                ? message : message.substring(0, getMaxLength()));
    }

    // 변환기는 이벤트에서 예외만 읽는다.
    private static final class MaskedLog extends LoggingEvent {

        private final IThrowableProxy failure;

        private MaskedLog(IThrowableProxy failure) {
            this.failure = failure;
        }

        @Override
        public IThrowableProxy getThrowableProxy() {
            return failure;
        }
    }

    private record MaskedThrowable(IThrowableProxy original, String message, String overridingMessage,
                                   IThrowableProxy cause, List<IThrowableProxy> suppressed) implements IThrowableProxy {

        @Override
        public String getMessage() {
            return message;
        }

        @Override
        public String getOverridingMessage() {
            return overridingMessage;
        }

        @Override
        public String getClassName() {
            return original.getClassName();
        }

        @Override
        public StackTraceElementProxy[] getStackTraceElementProxyArray() {
            return original.getStackTraceElementProxyArray();
        }

        @Override
        public int getCommonFrames() {
            return original.getCommonFrames();
        }

        @Override
        public IThrowableProxy getCause() {
            return cause;
        }

        @Override
        public IThrowableProxy[] getSuppressed() {
            return suppressed.toArray(IThrowableProxy[]::new);
        }

        @Override
        public boolean isCyclic() {
            return original.isCyclic();
        }
    }
}
