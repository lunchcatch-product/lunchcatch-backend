package com.lunchcatch.owner.client;

import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import jakarta.mail.internet.InternetAddress;
import java.io.UnsupportedEncodingException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class OwnerMailSender {

    // SMTP 응답의 앞부분이다. 예: "550 5.4.5" 는 Gmail 의 하루 발송 한도 초과다.
    private static final Pattern SMTP_CODE = Pattern.compile("^\\d{3}([ -]\\d\\.\\d+\\.\\d+)?");

    private final JavaMailSender mailSender;
    private final String from;

    public OwnerMailSender(JavaMailSender mailSender, @Value("${owner.mail.from}") String from)
            throws UnsupportedEncodingException {
        this.mailSender = mailSender;
        // 메일함에 주소 대신 보이는 이름이다. 헤더에 한글을 그대로 쓸 수 없어 인코딩한 문자열로 둔다.
        this.from = new InternetAddress(from, "런치캐치", "UTF-8").toString();
    }

    // 메일 서버가 받을 때까지 기다린다. 받지 않으면 OWNER-008 을 던진다.
    public void send(String to, String subject, String text) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(to);
        message.setSubject(subject);
        message.setText(text);
        try {
            mailSender.send(message);
        } catch (MailException e) {
            /*
             * 예외의 메시지에 받는 사람의 주소가 들어 있을 수 있어 종류와 SMTP 코드만 남긴다.
             * 같은 이유로 원인 예외도 넘기지 않는다.
             */
            Throwable cause = rootCause(e);
            log.error("event=OWNER_MAIL_SEND_FAILED reason={} smtpCode={}",
                    cause.getClass().getSimpleName(), smtpCode(cause));
            throw new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE);
        }
    }

    // 메일 서버가 거절한 예외는 cause 가 아니라 메시지별 예외 목록에 들어 있다.
    private static Throwable rootCause(MailException e) {
        Throwable cause = e;
        if (e instanceof MailSendException sendFailure && sendFailure.getMessageExceptions().length > 0) {
            cause = sendFailure.getMessageExceptions()[0];
        }
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static String smtpCode(Throwable cause) {
        Matcher matcher = SMTP_CODE.matcher(String.valueOf(cause.getMessage()));
        return matcher.find() ? matcher.group() : "none";
    }
}
