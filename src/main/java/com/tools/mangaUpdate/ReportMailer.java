package com.tools.mangaUpdate;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

/**
 * 透過 Gmail SMTP 將報告寄到指定信箱（通常與寄件者相同）。
 * <p>
 * 認證來源（優先順序）：環境變數覆寫 {@code mail.properties} 檔。
 * <ul>
 *   <li>{@code MANGA_MAIL_USER} / {@code mail.user} — Gmail 完整地址</li>
 *   <li>{@code MANGA_MAIL_APP_PASSWORD} / {@code mail.appPassword} — Google「應用程式密碼」</li>
 *   <li>{@code MANGA_MAIL_TO} / {@code mail.to} — 收件者（可省略，預設與寄件者相同）</li>
 * </ul>
 */
public final class ReportMailer {

	private static final Logger log = LoggerFactory.getLogger(ReportMailer.class);

	/** 寄信流程結果（給主控台提示用）。 */
	public enum MailSendOutcome {
		/** 已加 --no-mail */
		DISABLED,
		/** 未設定 mail.properties 或環境變數 */
		SKIPPED_NO_CREDENTIALS,
		SENT,
		FAILED
	}

	private static final String SMTP_HOST = "smtp.gmail.com";
	private static final int SMTP_PORT = 587;

	private ReportMailer() {
	}

	/**
	 * 若 {@code enabled} 為 true 且已取得帳密，則寄出；否則略過。
	 * 寄送失敗只記錄 log，不拋出（不影響報告已寫入磁碟）。
	 *
	 * @return 實際結果，供 {@link Main} 在主控台顯示提示
	 */
	public static MailSendOutcome sendIfEnabled(boolean enabled, String reportBody, Path reportPath) {
		if (!enabled) {
			return MailSendOutcome.DISABLED;
		}
		MailCredentials cred = MailCredentials.resolve();
		if (cred == null) {
			Path propsPath = Path.of("mail.properties").toAbsolutePath();
			log.warn("已啟用郵寄但未設定 Gmail 帳密，略過寄信。請建立 {} 或設定環境變數 MANGA_MAIL_USER / MANGA_MAIL_APP_PASSWORD。",
					propsPath);
			return MailSendOutcome.SKIPPED_NO_CREDENTIALS;
		}
		try {
			send(cred, reportBody, reportPath);
			log.info("報告已以郵件寄至：{}", cred.toAddress());
			return MailSendOutcome.SENT;
		} catch (Exception e) {
			log.error("Gmail 寄信失敗（報告仍已存檔）：{}", e.getMessage());
			log.debug("寄信例外詳情", e);
			return MailSendOutcome.FAILED;
		}
	}

	private static void send(MailCredentials cred, String reportBody, Path reportPath)
			throws MessagingException {
		Properties props = new Properties();
		props.put("mail.smtp.host", SMTP_HOST);
		props.put("mail.smtp.port", String.valueOf(SMTP_PORT));
		props.put("mail.smtp.auth", "true");
		props.put("mail.smtp.starttls.enable", "true");
		props.put("mail.smtp.ssl.protocols", "TLSv1.2");

		Session session = Session.getInstance(props, new Authenticator() {
			@Override
			protected PasswordAuthentication getPasswordAuthentication() {
				return new PasswordAuthentication(cred.user(), cred.appPassword());
			}
		});

		MimeMessage msg = new MimeMessage(session);
		msg.setFrom(new InternetAddress(cred.user()));
		msg.setRecipient(Message.RecipientType.TO, new InternetAddress(cred.toAddress()));
		String fileHint = reportPath != null ? reportPath.getFileName().toString() : "report";
		String subject = "[MangaUpdateChecker] 漫畫更新報告 "
				+ DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now())
				+ " (" + fileHint + ")";
		msg.setSubject(subject, StandardCharsets.UTF_8.name());
		// 明確指定 MIME charset，避免部分郵件客戶端誤判成 Latin-1 而亂碼
		msg.setContent(reportBody, "text/plain; charset=UTF-8");
		msg.saveChanges();

		Transport.send(msg);
	}

	private record MailCredentials(String user, String appPassword, String toAddress) {

		static MailCredentials resolve() {
			Properties file = loadMailProperties();

			String user = firstNonBlank(System.getenv("MANGA_MAIL_USER"), file.getProperty("mail.user"));
			String pass = firstNonBlank(System.getenv("MANGA_MAIL_APP_PASSWORD"), file.getProperty("mail.appPassword"));
			if (user == null || pass == null) {
				return null;
			}
			pass = pass.replaceAll("\\s+", "");
			String to = firstNonBlank(System.getenv("MANGA_MAIL_TO"), file.getProperty("mail.to"), user);
			return new MailCredentials(user.trim(), pass, to.trim());
		}

		private static Properties loadMailProperties() {
			Properties p = new Properties();
			Path path = Path.of("mail.properties");
			if (!Files.isRegularFile(path)) {
				return p;
			}
			try (Reader in = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
				p.load(in);
			} catch (IOException e) {
				log.warn("讀取 mail.properties 失敗：{}", e.getMessage());
			}
			return p;
		}

		private static String firstNonBlank(String... values) {
			if (values == null) {
				return null;
			}
			for (String v : values) {
				if (v != null && !v.isBlank()) {
					return v;
				}
			}
			return null;
		}
	}
}
