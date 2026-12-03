package ru.nomute.server.service;

import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;
import ru.nomute.server.config.NoMuteProperties;

import java.nio.charset.StandardCharsets;

@Service
public class SmtpMailService {
    private final NoMuteProperties props;
    private final JavaMailSenderImpl sender;

    public SmtpMailService(NoMuteProperties props) {
        this.props = props;
        sender = new JavaMailSenderImpl();
        sender.setHost(props.smtpHost());
        sender.setPort(props.smtpPort());
        sender.setUsername(props.smtpUser());
        sender.setPassword(props.smtpPassword());
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());
        var settings = sender.getJavaMailProperties();
        settings.setProperty("mail.smtp.auth", Boolean.toString(!props.smtpUser().isBlank()));
        settings.setProperty("mail.smtp.ssl.enable", Boolean.toString(props.smtpPort() == 465));
        settings.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        settings.setProperty("mail.smtp.starttls.enable", Boolean.toString(props.smtpPort() != 465));
        settings.setProperty("mail.smtp.starttls.required", Boolean.toString(props.smtpPort() != 465));
        settings.setProperty("mail.smtp.connectiontimeout", "30000");
        settings.setProperty("mail.smtp.timeout", "30000");
        settings.setProperty("mail.smtp.writetimeout", "30000");
    }

    public boolean configured() { return !props.smtpHost().isBlank(); }

    public void sendCode(String email, String code) {
        var message = new SimpleMailMessage();
        message.setFrom("NoMute <" + (props.smtpFrom().isBlank() ? props.smtpUser() : props.smtpFrom()) + ">");
        message.setTo(email);
        message.setSubject("Код NoMute: " + code);
        message.setText("Ваш код для регистрации в NoMute: " + code + "\n\nВведите его на экране регистрации. Код действует "
                + props.emailCodeMinutes() + " минут.\nЕсли вы не регистрировались в NoMute, просто не обращайте внимания на это письмо.\n");
        sender.send(message);
    }
}
