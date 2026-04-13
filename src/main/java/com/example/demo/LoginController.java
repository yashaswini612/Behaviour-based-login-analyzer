package com.example.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lowagie.text.Document;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.PdfWriter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.bind.annotation.*;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@CrossOrigin("*")
public class LoginController {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private LoginHistoryRepository historyRepo;

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${spring.mail.username:}")
    private String mailFrom;

    @Value("${spring.mail.password:}")
    private String mailPassword;

    @Value("${app.otp.expiry:300000}")
    private long otpExpiryMs;

    @Value("${app.sms.enabled:false}")
    private boolean smsEnabled;

    @Value("${app.sms.api.url:}")
    private String smsApiUrl;

    @Value("${app.sms.api.key:}")
    private String smsApiKey;

    @Value("${app.sms.provider:generic}")
    private String smsProvider;

    @Value("${app.sms.twilio.account-sid:}")
    private String twilioAccountSid;

    @Value("${app.sms.twilio.auth-token:}")
    private String twilioAuthToken;

    @Value("${app.sms.twilio.from-number:}")
    private String twilioFromNumber;

    @Value("${app.otp.debug.expose:false}")
    private boolean exposeOtpForDebug;

    private final Map<String, OtpEntry> otpStore = new ConcurrentHashMap<>();
    private final Map<String, PendingLoginSession> pendingLoginStore = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Random random = new Random();

    private static class OtpEntry {
        private final String code;
        private final long expiresAt;

        private OtpEntry(String code, long expiresAt) {
            this.code = code;
            this.expiresAt = expiresAt;
        }
    }

    private static class PendingLoginSession {
        private final String ip;
        private final String deviceId;
        private final String location;
        private final long expiresAt;

        private PendingLoginSession(String ip, String deviceId, String location, long expiresAt) {
            this.ip = ip;
            this.deviceId = deviceId;
            this.location = location;
            this.expiresAt = expiresAt;
        }
    }

    private String normalizeIp(String ip) {
        if (ip == null) {
            return "";
        }
        String cleaned = ip.trim();
        if (cleaned.startsWith("::ffff:")) {
            cleaned = cleaned.substring(7);
        }
        int commaIndex = cleaned.indexOf(",");
        if (commaIndex > 0) {
            cleaned = cleaned.substring(0, commaIndex).trim();
        }
        return cleaned;
    }

    private boolean isUnusableIp(String ip) {
        return ip == null || ip.isBlank() || "0.0.0.0".equals(ip) || "::1".equals(ip) || "127.0.0.1".equals(ip);
    }

    private String resolveIp(String providedIp, HttpServletRequest request) {
        String ip = normalizeIp(providedIp);
        if (!isUnusableIp(ip)) {
            return ip;
        }

        String headerIp = normalizeIp(request.getHeader("X-Forwarded-For"));
        if (!isUnusableIp(headerIp)) {
            return headerIp;
        }

        headerIp = normalizeIp(request.getHeader("X-Real-IP"));
        if (!isUnusableIp(headerIp)) {
            return headerIp;
        }

        return normalizeIp(request.getRemoteAddr());
    }

    private String fetchLocation(String urlString, String cityField, String countryField) throws Exception {
        URL url = new URL(urlString);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");
        conn.setRequestProperty("Accept", "application/json");

        try (Scanner s = new Scanner(conn.getInputStream()).useDelimiter("\\A")) {
            String result = s.hasNext() ? s.next() : "";
            JsonNode root = objectMapper.readTree(result);
            String city = root.path(cityField).asText("");
            String country = root.path(countryField).asText("");

            if (!city.isBlank() && !country.isBlank()) {
                return city + ", " + country;
            }
            if (!country.isBlank()) {
                return country;
            }
        }
        return "Unknown";
    }

    public String getLocation(String ip) {
        String normalizedIp = normalizeIp(ip);
        if (isUnusableIp(normalizedIp)) {
            return "Unknown";
        }

        try {
            String location = fetchLocation("https://ipapi.co/" + normalizedIp + "/json/", "city", "country_name");
            if (!"Unknown".equals(location)) {
                return location;
            }
        } catch (Exception ignored) {
        }

        try {
            String location = fetchLocation("https://ipwho.is/" + normalizedIp, "city", "country");
            if (!"Unknown".equals(location)) {
                return location;
            }
        } catch (Exception ignored) {
        }

        try {
            return fetchLocation("http://ip-api.com/json/" + normalizedIp, "city", "country");
        } catch (Exception ignored) {
            return "Unknown";
        }
    }

    private Map<String, String> parseLocationParts(String location) {
        Map<String, String> map = new HashMap<>();
        if (location == null || location.isBlank() || "Unknown".equalsIgnoreCase(location)) {
            map.put("city", "Unknown");
            map.put("country", "Unknown");
            map.put("location", "Unknown");
            return map;
        }
        if (location.contains(",")) {
            String[] parts = location.split(",", 2);
            map.put("city", parts[0].trim());
            map.put("country", parts[1].trim());
        } else {
            map.put("city", "Unknown");
            map.put("country", location.trim());
        }
        map.put("location", location);
        return map;
    }

    private String resolveLocation(Map<String, Object> data, String ip) {
        String location = data.get("location") instanceof String ? ((String) data.get("location")).trim() : "";
        String city = data.get("city") instanceof String ? ((String) data.get("city")).trim() : "";
        String country = data.get("country") instanceof String ? ((String) data.get("country")).trim() : "";
        String timezone = data.get("timezone") instanceof String ? ((String) data.get("timezone")).trim() : "";

        if (!location.isBlank() && !"Unknown".equalsIgnoreCase(location)) {
            return location;
        }
        if (!city.isBlank() && !country.isBlank()) {
            return city + ", " + country;
        }
        if (!country.isBlank()) {
            return country;
        }
        String resolved = getLocation(ip);
        if (!"Unknown".equalsIgnoreCase(resolved)) {
            return resolved;
        }
        if (!timezone.isBlank()) {
            return timezone;
        }
        return "Unknown";
    }

    private String generateOtp() {
        return String.valueOf(100000 + random.nextInt(900000));
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.isBlank()) {
            return "";
        }
        String digits = phone.replaceAll("[^0-9]", "");
        if (digits.length() <= 4) {
            return "****";
        }
        return "******" + digits.substring(digits.length() - 4);
    }

    private boolean trySendOtpEmail(String toEmail, String otp) {
        if (mailSender == null || mailFrom == null || mailFrom.isBlank() || mailFrom.contains("YOUR_REAL_GMAIL")) {
            return false;
        }

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(mailFrom);
        message.setTo(toEmail);
        message.setSubject("Your Login OTP");
        message.setText("Your OTP is: " + otp + "\nThis OTP expires in " + (otpExpiryMs / 60000) + " minutes.");
        mailSender.send(message);
        return true;
    }

    private boolean trySendOtpSms(String phone, String otp) {
        if (!smsEnabled || phone == null || phone.isBlank()) {
            return false;
        }

        try {
            if ("twilio".equalsIgnoreCase(smsProvider)) {
                String toPhone = normalizePhoneForSms(phone);
                String endpoint = "https://api.twilio.com/2010-04-01/Accounts/" + twilioAccountSid + "/Messages.json";
                URL url = new URL(endpoint);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);

                String basic = Base64.getEncoder().encodeToString((twilioAccountSid + ":" + twilioAuthToken).getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Authorization", "Basic " + basic);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");

                String body = "From=" + URLEncoder.encode(twilioFromNumber, StandardCharsets.UTF_8)
                        + "&To=" + URLEncoder.encode(toPhone, StandardCharsets.UTF_8)
                        + "&Body=" + URLEncoder.encode("Your login OTP is " + otp + ". Valid for " + (otpExpiryMs / 60000) + " minutes.", StandardCharsets.UTF_8);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }

                int status = conn.getResponseCode();
                return status >= 200 && status < 300;
            } else {
                URL url = new URL(smsApiUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer " + smsApiKey);
                conn.setDoOutput(true);

                String payload = objectMapper.writeValueAsString(Map.of(
                        "to", phone,
                        "message", "Your login OTP is " + otp + ". Valid for " + (otpExpiryMs / 60000) + " minutes."
                ));

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.getBytes(StandardCharsets.UTF_8));
                }

                int status = conn.getResponseCode();
                return status >= 200 && status < 300;
            }
        } catch (Exception e) {
            return false;
        }
    }

    private String getEmailSetupIssue() {
        if (mailSender == null) return "Mail sender bean not available";
        if (mailFrom == null || mailFrom.isBlank()) return "spring.mail.username is empty";
        if (mailFrom.contains("YOUR_REAL_GMAIL") || mailFrom.contains("yourgmail")) return "spring.mail.username is still placeholder";
        if (mailPassword == null || mailPassword.isBlank()) return "spring.mail.password is empty";
        if (mailPassword.contains("APP_PASSWORD") || mailPassword.contains("your_16_char")) return "spring.mail.password is still placeholder";
        return null;
    }

    private String getSmsSetupIssue(String phone) {
        if (phone == null || phone.isBlank()) return "Phone number missing";
        if (!smsEnabled) return "app.sms.enabled=false";
        if ("twilio".equalsIgnoreCase(smsProvider)) {
            if (twilioAccountSid == null || twilioAccountSid.isBlank()) return "app.sms.twilio.account-sid is empty";
            if (twilioAuthToken == null || twilioAuthToken.isBlank()) return "app.sms.twilio.auth-token is empty";
            if (twilioFromNumber == null || twilioFromNumber.isBlank()) return "app.sms.twilio.from-number is empty";
        } else {
            if (smsApiUrl == null || smsApiUrl.isBlank()) return "app.sms.api.url is empty";
            if (smsApiKey == null || smsApiKey.isBlank()) return "app.sms.api.key is empty";
        }
        return null;
    }

    private String normalizePhoneForSms(String phone) {
        String cleaned = phone == null ? "" : phone.trim().replaceAll("\\s+", "");
        if (cleaned.startsWith("+")) {
            return cleaned;
        }
        String digits = cleaned.replaceAll("[^0-9]", "");
        if (digits.length() == 10) {
            return "+91" + digits;
        }
        if (digits.length() > 10) {
            return "+" + digits;
        }
        return cleaned;
    }

    private void updateUserContext(User user, String ip, String deviceId, String location) {
        user.setLastIp(ip);
        user.setDeviceId(deviceId);

        if (location.contains(",")) {
            String[] parts = location.split(",", 2);
            user.setCity(parts[0].trim());
            user.setCountry(parts[1].trim());
        } else if (!"Unknown".equalsIgnoreCase(location)) {
            user.setCity("Unknown");
            user.setCountry(location);
        }
        userRepository.save(user);
    }

    private Map<String, Object> successResponse(String risk, String location) {
        Map<String, Object> res = new HashMap<>();
        res.put("status", "LOGIN_SUCCESS");
        res.put("location", location);
        res.put("risk", risk);
        return res;
    }

    private Map<String, Object> blockedResponse(String reason, String location, String risk) {
        Map<String, Object> res = new HashMap<>();
        res.put("status", "BLOCKED");
        res.put("reason", reason);
        if (location != null) {
            res.put("location", location);
        }
        if (risk != null) {
            res.put("risk", risk);
        }
        return res;
    }

    @PostMapping("/register")
    public Map<String, String> register(@RequestBody User user) {
        Map<String, String> res = new HashMap<>();

        if (userRepository.existsByEmail(user.getEmail())) {
            res.put("status", "EXISTS");
            return res;
        }

        userRepository.save(user);
        res.put("status", "REGISTER_SUCCESS");
        return res;
    }

    @PostMapping("/analyze-login")
    public Map<String, Object> login(@RequestBody Map<String, Object> data, HttpServletRequest request) {
        String email = (String) data.get("email");
        String password = (String) data.get("password");
        String deviceId = (String) data.get("deviceId");
        String ip = resolveIp((String) data.get("ip"), request);
        List<?> mouseData = (List<?>) data.get("mouseData");
        Object mouseCountObj = data.get("mouseCount");
        String location = resolveLocation(data, ip);

        Optional<User> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty()) {
            return blockedResponse("User does not exist", location, "HIGH");
        }

        User user = userOpt.get();
        if (!user.getPassword().equals(password)) {
            return blockedResponse("Invalid password", location, "HIGH");
        }

        int mouseCount = 0;
        if (mouseCountObj instanceof Number number) {
            mouseCount = Math.max(0, number.intValue());
        } else if (mouseData != null) {
            mouseCount = mouseData.size();
        }

        int effectiveMouseCount = mouseCount;
        boolean hasMouse = effectiveMouseCount > 2;
        if (hasMouse) {
            updateUserContext(user, ip, deviceId, location);
            saveHistory(email, ip, location, deviceId);
            Map<String, Object> res = successResponse("LOW", location);
            res.put("mouseCount", effectiveMouseCount);
            res.put("ip", ip);
            res.put("deviceId", deviceId);
            return res;
        }

        pendingLoginStore.put(email, new PendingLoginSession(ip, deviceId, location, System.currentTimeMillis() + otpExpiryMs));

        Map<String, Object> res = new HashMap<>();
        res.put("status", "OTP_CHANNEL_REQUIRED");
        res.put("risk", "MEDIUM");
        res.put("location", location);
        res.put("mouseCount", effectiveMouseCount);
        res.put("ip", ip);
        res.put("deviceId", deviceId);

        List<String> methods = new ArrayList<>();
        methods.add("EMAIL");
        if (user.getPhone() != null && !user.getPhone().isBlank()) {
            methods.add("PHONE");
            res.put("phoneMasked", maskPhone(user.getPhone()));
        }
        res.put("methods", methods);
        return res;
    }

    @PostMapping("/send-otp")
    public Map<String, Object> sendOtp(@RequestBody Map<String, Object> data) {
        String email = (String) data.get("email");
        String channel = ((String) data.getOrDefault("channel", "EMAIL")).toUpperCase(Locale.ROOT);
        String inputPhone = data.get("phone") instanceof String ? ((String) data.get("phone")).trim() : "";

        PendingLoginSession session = pendingLoginStore.get(email);
        if (session == null || System.currentTimeMillis() > session.expiresAt) {
            pendingLoginStore.remove(email);
            return blockedResponse("Session expired. Please login again.", "Unknown", "MEDIUM");
        }

        Optional<User> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty()) {
            return blockedResponse("User does not exist", session.location, "HIGH");
        }

        User user = userOpt.get();
        String effectivePhone = (user.getPhone() == null || user.getPhone().isBlank()) ? inputPhone : user.getPhone();
        if ((user.getPhone() == null || user.getPhone().isBlank()) && !inputPhone.isBlank()) {
            user.setPhone(inputPhone);
            userRepository.save(user);
        }

        if ("PHONE".equals(channel) && (effectivePhone == null || effectivePhone.isBlank())) {
            Map<String, Object> err = blockedResponse("Phone number required for phone OTP", session.location, "MEDIUM");
            err.put("status", "OTP_CHANNEL_REQUIRED");
            return err;
        }

        String otp = generateOtp();
        otpStore.put(email, new OtpEntry(otp, System.currentTimeMillis() + otpExpiryMs));

        boolean sent = false;
        String failureReason = null;
        if ("PHONE".equals(channel)) {
            failureReason = getSmsSetupIssue(effectivePhone);
            if (failureReason != null) {
                sent = false;
            } else {
                sent = trySendOtpSms(effectivePhone, otp);
                if (!sent) failureReason = "SMS provider rejected request";
            }
        } else {
            channel = "EMAIL";
            failureReason = getEmailSetupIssue();
            if (failureReason != null) {
                sent = false;
            } else {
                sent = trySendOtpEmail(user.getEmail(), otp);
                if (!sent) failureReason = "SMTP send failed (check app password / security settings)";
            }
        }

        Map<String, Object> res = new HashMap<>();
        res.put("status", "OTP_SENT");
        res.put("risk", "MEDIUM");
        res.put("channel", channel);
        res.put("location", session.location);
        res.put("ip", session.ip);
        res.put("deviceId", session.deviceId);
        res.put("sent", sent);
        res.put("message", sent ? "OTP dispatch initiated. Check inbox/spam or SMS inbox." : "OTP not sent.");
        if (!sent && failureReason != null) {
            res.put("failureReason", failureReason);
            if ("EMAIL".equals(channel)) {
                res.put("configHint", "Set real app.mail.username and app.mail.password in application-secrets.properties, then restart app.");
            } else {
                if ("twilio".equalsIgnoreCase(smsProvider)) {
                    res.put("configHint", "For Twilio: set app.sms.enabled=true, app.sms.provider=twilio, app.sms.twilio.account-sid, app.sms.twilio.auth-token, app.sms.twilio.from-number. Trial accounts must verify destination number.");
                } else {
                    res.put("configHint", "Enable SMS in application.properties (app.sms.enabled=true) and set app.sms.api.url/app.sms.api.key.");
                }
            }
        }
        if (!sent && exposeOtpForDebug) {
            res.put("otp", otp);
        }
        return res;
    }

    @PostMapping("/verify-otp")
    public Map<String, Object> verifyOtp(@RequestBody Map<String, Object> data) {
        String email = (String) data.get("email");
        String otp = (String) data.get("otp");

        PendingLoginSession session = pendingLoginStore.get(email);
        if (session == null || System.currentTimeMillis() > session.expiresAt) {
            pendingLoginStore.remove(email);
            return blockedResponse("Session expired. Please login again.", "Unknown", "MEDIUM");
        }

        if (email == null || otp == null || otp.isBlank()) {
            return blockedResponse("Email and OTP are required", session.location, "MEDIUM");
        }

        OtpEntry entry = otpStore.get(email);
        if (entry == null) {
            return blockedResponse("No OTP found. Request OTP again.", session.location, "MEDIUM");
        }

        if (System.currentTimeMillis() > entry.expiresAt) {
            otpStore.remove(email);
            return blockedResponse("OTP expired. Request OTP again.", session.location, "MEDIUM");
        }

        if (!entry.code.equals(otp)) {
            return blockedResponse("Invalid OTP", session.location, "MEDIUM");
        }

        Optional<User> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty()) {
            return blockedResponse("User does not exist", session.location, "HIGH");
        }

        otpStore.remove(email);
        pendingLoginStore.remove(email);

        User user = userOpt.get();
        updateUserContext(user, session.ip, session.deviceId, session.location);
        saveHistory(email, session.ip, session.location, session.deviceId);
        Map<String, Object> res = successResponse("MEDIUM", session.location);
        res.put("ip", session.ip);
        res.put("deviceId", session.deviceId);
        return res;
    }

    private void saveHistory(String email, String ip, String location, String deviceId) {
        LoginHistory h = new LoginHistory();
        h.setEmail(email);
        h.setIp(ip);
        h.setDeviceId(deviceId);
        h.setLoginTime(LocalDateTime.now());

        if (location != null && location.contains(",")) {
            String[] parts = location.split(",", 2);
            h.setCity(parts[0].trim());
            h.setCountry(parts[1].trim());
        } else {
            h.setCity("Unknown");
            h.setCountry(location == null || location.isBlank() ? "Unknown" : location);
        }

        historyRepo.save(h);
    }

    @GetMapping("/history/{email}")
    public List<LoginHistory> getHistory(@PathVariable String email) {
        return historyRepo.findByEmail(email);
    }

    @GetMapping("/resolve-location")
    public Map<String, String> resolveLocationByIp(@RequestParam String ip) {
        String location = getLocation(ip);
        Map<String, String> res = parseLocationParts(location);
        res.put("ip", ip == null ? "" : ip);
        return res;
    }

    @PostMapping("/generate-report")
    public ResponseEntity<byte[]> pdf(@RequestBody Map<String, Object> data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Document doc = new Document();
        PdfWriter.getInstance(doc, out);
        doc.open();

        doc.add(new Paragraph("Login Report"));
        doc.add(new Paragraph("Status: " + data.get("status")));

        doc.close();

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=report.pdf")
                .contentType(MediaType.APPLICATION_PDF)
                .body(out.toByteArray());
    }
}
