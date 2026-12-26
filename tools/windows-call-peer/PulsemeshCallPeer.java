import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;

/**
 * Pulsemesh Windows call-signalling peer.
 * JDK 17+, standard library only. Implements the current authenticated call wire protocol.
 */
public final class PulsemeshCallPeer {
    private static final int CONTROL_PORT = 48110;
    private static final byte[] DOMAIN = "Pulsemesh authenticated ECDH handshake v1".getBytes(StandardCharsets.UTF_8);
    private static final Path PRIVATE_FILE = Path.of("pulsemesh-test-identity.pk8");
    private static final Path PUBLIC_FILE = Path.of("pulsemesh-test-identity.pub");
    private static final SecureRandom RANDOM = new SecureRandom();

    public static void main(String[] args) {
        try {
            if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
                usage();
                return;
            }
            KeyPair identity = loadOrCreateIdentity();
            String ownFingerprint = sha256(identity.getPublic().getEncoded());
            System.out.println("PC test-peer SHA-256 fingerprint:");
            System.out.println(ownFingerprint);
            System.out.println("Keep the two identity files in this folder; the fingerprint must remain unchanged.");
            if (args[0].equalsIgnoreCase("identity")) return;
            if (!args[0].equalsIgnoreCase("call") || args.length < 4) {
                usage();
                System.exit(2);
            }
            String host = args[1];
            int port = Integer.parseInt(args[2]);
            String phoneFingerprint = normalizeFingerprint(args[3]);
            long holdMs = args.length >= 5 ? Long.parseLong(args[4]) : 10000L;
            runCall(identity, host, port, phoneFingerprint, holdMs);
        } catch (Exception e) {
            System.err.println("TEST PEER ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void usage() {
        System.out.println("Pulsemesh Windows call test peer (JDK 17+)");
        System.out.println("  java PulsemeshCallPeer.java identity");
        System.out.println("  java PulsemeshCallPeer.java call <phone-ip> [48110] <phone-sha256> [hold-ms]");
        System.out.println("Example:");
        System.out.println("  java PulsemeshCallPeer.java call 192.168.43.1 48110 <PHONE_FINGERPRINT> 10000");
        System.out.println("The PC fingerprint printed above must first be added under Pulsemesh > Trusted devices.");
    }

    private static KeyPair loadOrCreateIdentity() throws Exception {
        KeyFactory factory = KeyFactory.getInstance("EC");
        if (Files.exists(PRIVATE_FILE) && Files.exists(PUBLIC_FILE)) {
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(PRIVATE_FILE)));
            PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(PUBLIC_FILE)));
            return new KeyPair(publicKey, privateKey);
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        Files.write(PRIVATE_FILE, pair.getPrivate().getEncoded(), StandardOpenOption.CREATE_NEW);
        Files.write(PUBLIC_FILE, pair.getPublic().getEncoded(), StandardOpenOption.CREATE_NEW);
        return pair;
    }

    private static void runCall(KeyPair identity, String host, int port, String phoneFingerprint, long holdMs) throws Exception {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid TCP port");
        try (DatagramSocket mediaSocket = new DatagramSocket(0);
             Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), 7000);
            socket.setSoTimeout(120000);
            System.out.println("TCP connected to " + host + ":" + port);
            SecureChannel channel = handshake(socket, identity, phoneFingerprint, mediaSocket.getLocalPort());
            System.out.println("AUTHENTICATED: signed ECDH handshake and phone fingerprint verified.");
            System.out.println("PC UDP media test port: " + mediaSocket.getLocalPort());

            UUID callId = UUID.randomUUID();
            int shortId = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getPublic().getEncoded())).getInt();
            channel.send(signal(1, callId, shortId, 0, "", mediaSocket.getLocalPort(), 1, 16000));
            System.out.println("INVITE sent. Accept or decline the incoming call on the vivo Y93.");

            CallMessage response = channel.receive();
            if (response == null) throw new EOFException("Phone closed signalling before replying");
            if (!response.callId.equals(callId)) throw new IOException("Received a different call ID");
            if (response.type == 3) {
                System.out.println("PHONE DECLINED the invitation.");
                return;
            }
            if (response.type != 2) throw new IOException("Expected ACCEPT or DECLINE; received type " + response.type);
            if (response.codec != 1 || response.sampleRate != 16000) {
                throw new IOException("Phone accepted with an unexpected media format");
            }
            System.out.println("ACCEPT received. The Android app completed the incoming-call acceptance path.");
            System.out.println("Keeping signalling open for " + holdMs + " ms; then sending BYE.");
            long deadline = System.currentTimeMillis() + Math.max(0, holdMs);
            mediaSocket.setSoTimeout(250);
            while (System.currentTimeMillis() < deadline) {
                try {
                    byte[] packet = new byte[2048];
                    DatagramPacket datagram = new DatagramPacket(packet, packet.length);
                    mediaSocket.receive(datagram);
                    System.out.println("UDP media datagram received (" + datagram.getLength() + " bytes) from " + datagram.getAddress());
                } catch (SocketTimeoutException ignored) {
                    // Keep the UDP endpoint alive while the accepted call is held.
                }
            }
            channel.send(signal(4, callId, shortId, response.senderShortId, "", 0, 0, 0));
            System.out.println("BYE sent. Waiting for Android to close the call.");
            try {
                CallMessage finalMessage = channel.receive();
                System.out.println(finalMessage == null ? "Phone closed the signalling channel cleanly." :
                        "Received post-BYE signal type " + finalMessage.type);
            } catch (SocketTimeoutException ignored) {
                System.out.println("No further signal (normal after BYE).");
            }
        }
    }

    private static SecureChannel handshake(Socket socket, KeyPair identity, String expectedFingerprint, int udpPort) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ephemeral = generator.generateKeyPair();
        byte role = 1; // initiator
        byte[] identityBytes = identity.getPublic().getEncoded();
        byte[] ephemeralBytes = ephemeral.getPublic().getEncoded();
        byte[] signed = signedPayload(role, identityBytes, ephemeralBytes);
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(identity.getPrivate());
        signature.update(signed);
        byte[] sig = signature.sign();

        ByteArrayOutputStream offerBytes = new ByteArrayOutputStream();
        DataOutputStream offer = new DataOutputStream(offerBytes);
        offer.writeByte(1);
        offer.writeByte(role);
        writeField(offer, identityBytes);
        writeField(offer, ephemeralBytes);
        writeField(offer, sig);
        offer.flush();
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(offerBytes.size());
        out.write(offerBytes.toByteArray());
        out.flush();

        DataInputStream in = new DataInputStream(socket.getInputStream());
        int remoteLength = in.readInt();
        if (remoteLength < 11 || remoteLength > 10240) throw new IOException("Invalid phone handshake length");
        byte[] remote = new byte[remoteLength];
        in.readFully(remote);
        DataInputStream remoteIn = new DataInputStream(new ByteArrayInputStream(remote));
        if (remoteIn.readUnsignedByte() != 1 || remoteIn.readUnsignedByte() != 2)
            throw new IOException("Phone handshake version or role is invalid");
        byte[] remoteIdentity = readField(remoteIn, 4096);
        byte[] remoteEphemeral = readField(remoteIn, 4096);
        byte[] remoteSignature = readField(remoteIn, 1024);
        if (remoteIn.available() != 0) throw new IOException("Trailing bytes in phone handshake");
        String actualFingerprint = sha256(remoteIdentity);
        if (!actualFingerprint.equalsIgnoreCase(expectedFingerprint))
            throw new SecurityException("Phone fingerprint mismatch. Expected " + expectedFingerprint + " but received " + actualFingerprint);
        PublicKey remoteIdentityKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(remoteIdentity));
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(remoteIdentityKey);
        verifier.update(signedPayload((byte)2, remoteIdentity, remoteEphemeral));
        if (!verifier.verify(remoteSignature)) throw new SecurityException("Phone handshake signature is invalid");

        PublicKey remoteEphemeralKey = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(remoteEphemeral));
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(ephemeral.getPrivate());
        agreement.doPhase(remoteEphemeralKey, true);
        byte[] shared = agreement.generateSecret();
        byte[] transcript = concat(ephemeralBytes, remoteEphemeral);
        byte[] salt = MessageDigest.getInstance("SHA-256").digest(transcript);
        byte[] stream = hkdf(shared, salt, "Pulsemesh secure transport v1".getBytes(StandardCharsets.UTF_8), 72);
        byte[] datagram = hkdf(shared, salt, "Pulsemesh secure datagram v1".getBytes(StandardCharsets.UTF_8), 72);
        Arrays.fill(shared, (byte)0);
        byte[] sessionId = Arrays.copyOf(salt, 16);
        // Initiator sends with initiator keys and receives with responder keys.
        return new SecureChannel(in, out,
                Arrays.copyOfRange(stream, 0, 32), Arrays.copyOfRange(stream, 32, 64),
                Arrays.copyOfRange(stream, 64, 68), Arrays.copyOfRange(stream, 68, 72),
                sessionId);
    }

    private static byte[] signedPayload(byte role, byte[] identity, byte[] ephemeral) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(DOMAIN);
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(role);
        writeField(out, identity);
        writeField(out, ephemeral);
        return bytes.toByteArray();
    }

    private static void writeField(DataOutputStream out, byte[] field) throws IOException {
        if (field.length > 65535) throw new IOException("Handshake field too large");
        out.writeShort(field.length);
        out.write(field);
    }

    private static byte[] readField(DataInputStream in, int max) throws IOException {
        int length = in.readUnsignedShort();
        if (length < 1 || length > max) throw new IOException("Invalid handshake field size");
        byte[] result = new byte[length];
        in.readFully(result);
        return result;
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder value = new StringBuilder();
        for (byte b : hash) value.append(String.format("%02x", b & 0xff));
        return value.toString();
    }

    private static String normalizeFingerprint(String value) {
        String normalized = value.replace(":", "").replace(" ", "").toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Phone fingerprint must be 64 hexadecimal characters");
        return normalized;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    private static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int length) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        byte[] result = new byte[length];
        byte[] previous = new byte[0];
        int offset = 0;
        int counter = 1;
        while (offset < length) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(previous);
            mac.update(info);
            mac.update((byte)counter++);
            byte[] block = mac.doFinal();
            int count = Math.min(block.length, length - offset);
            System.arraycopy(block, 0, result, offset, count);
            previous = block;
            offset += count;
        }
        Arrays.fill(prk, (byte)0);
        Arrays.fill(previous, (byte)0);
        return result;
    }

    private static CallMessage signal(int type, UUID id, int sender, int recipient, String ip,
                                      int udpPort, int codec, int sampleRate) throws IOException {
        byte[] ipBytes = ip.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(0x43);
        out.writeByte(1);
        out.writeByte(type);
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
        out.writeInt(sender);
        out.writeInt(recipient);
        out.writeShort(ipBytes.length);
        out.write(ipBytes);
        out.writeInt(udpPort);
        out.writeInt(codec);
        out.writeInt(sampleRate);
        out.writeLong(System.currentTimeMillis());
        return new CallMessage(type, id, sender, recipient, ip, udpPort, codec, sampleRate, bytes.toByteArray());
    }

    private static final class CallMessage {
        final int type, senderShortId, recipientShortId, udpPort, codec, sampleRate;
        final UUID callId;
        final String senderIp;
        final byte[] encoded;
        CallMessage(int type, UUID callId, int sender, int recipient, String ip, int udp, int codec, int rate, byte[] encoded) {
            this.type=type; this.callId=callId; this.senderShortId=sender; this.recipientShortId=recipient;
            this.senderIp=ip; this.udpPort=udp; this.codec=codec; this.sampleRate=rate; this.encoded=encoded;
        }
    }

    private static final class SecureChannel {
        final DataInputStream in;
        final DataOutputStream out;
        final byte[] sendKey, receiveKey, sendPrefix, receivePrefix, sessionId;
        long sendSequence=0, receiveSequence=0;
        SecureChannel(DataInputStream in, DataOutputStream out, byte[] sendKey, byte[] receiveKey,
                      byte[] sendPrefix, byte[] receivePrefix, byte[] sessionId) {
            this.in=in; this.out=out; this.sendKey=sendKey; this.receiveKey=receiveKey;
            this.sendPrefix=sendPrefix; this.receivePrefix=receivePrefix; this.sessionId=sessionId;
        }
        synchronized void send(CallMessage message) throws Exception {
            byte[] seq=ByteBuffer.allocate(8).putLong(sendSequence).array();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(sendKey,"AES"),new GCMParameterSpec(128,concat(sendPrefix,seq)));
            cipher.updateAAD(sessionId); cipher.updateAAD(seq);
            byte[] encrypted=concat(seq,cipher.doFinal(message.encoded));
            out.writeInt(encrypted.length); out.write(encrypted); out.flush(); sendSequence++;
        }
        synchronized CallMessage receive() throws Exception {
            int length=in.readInt();
            if(length<25 || length>4096) throw new IOException("Invalid encrypted signal frame length: "+length);
            byte[] packet=new byte[length]; in.readFully(packet);
            byte[] seq=Arrays.copyOfRange(packet,0,8);
            long actual=ByteBuffer.wrap(seq).getLong();
            if(actual!=receiveSequence) throw new SecurityException("Unexpected signal sequence: "+actual);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(receiveKey,"AES"),new GCMParameterSpec(128,concat(receivePrefix,seq)));
            cipher.updateAAD(sessionId); cipher.updateAAD(seq);
            byte[] plain=cipher.doFinal(packet,8,packet.length-8);
            receiveSequence++;
            ByteBuffer b=ByteBuffer.wrap(plain);
            if((b.get()&255)!=0x43 || (b.get()&255)!=1) throw new IOException("Invalid call signal header");
            int type=b.get()&255;
            UUID id=new UUID(b.getLong(),b.getLong());
            int sender=b.getInt(), recipient=b.getInt();
            int ipLength=b.getShort()&0xffff;
            if(ipLength>1024 || b.remaining()<ipLength+24) throw new IOException("Invalid signal IP field");
            byte[] ip=new byte[ipLength]; b.get(ip);
            int udp=b.getInt(), codec=b.getInt(), rate=b.getInt(); b.getLong();
            if(b.hasRemaining()) throw new IOException("Trailing signal bytes");
            return new CallMessage(type,id,sender,recipient,new String(ip,StandardCharsets.UTF_8),udp,codec,rate,plain);
        }
    }
}