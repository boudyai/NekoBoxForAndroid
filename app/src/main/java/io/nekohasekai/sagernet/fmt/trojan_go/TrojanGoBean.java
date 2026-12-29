package io.nekohasekai.sagernet.fmt.trojan_go;

import androidx.annotation.NonNull;

import com.esotericsoftware.kryo.io.ByteBufferInput;
import com.esotericsoftware.kryo.io.ByteBufferOutput;

import org.jetbrains.annotations.NotNull;

import io.nekohasekai.sagernet.fmt.AbstractBean;
import io.nekohasekai.sagernet.fmt.KryoConverters;
import moe.matsuri.nb4a.utils.JavaUtil;

public class TrojanGoBean extends AbstractBean {

    /**
     * Trojan password.
     * Required, must not be empty, and non-ASCII printable characters are discouraged.
     * Must be encoded with encodeURIComponent.
     */
    public String password;

    /**
     * Custom TLS SNI.
     * When omitted, defaults to trojan-host. Must not be empty.
     * <p>
     * Must be encoded with encodeURIComponent.
     */
    public String sni;

    /**
     * Transport type.
     * Defaults to "original" when omitted; must not be empty.
     * Supported values are "original" and "ws" (future values may include "h2", "h2+ws", etc.).
     * <p>
     * "original" uses the standard Trojan transport and cannot easily pass through a CDN.
     * "ws" uses WSS as the transport layer.
     */
    public String type;

    /**
     * Custom HTTP Host header.
     * Optional; defaults to trojan-host when omitted.
     * May be empty, though this can lead to unexpected behavior.
     * <p>
     * Warning: For non-standard ports (not 80 / 443), RFC specifies appending the port to the Host
     * header (e.g., example.com:44333). Decide whether to follow this based on your server setup.
     * <p>
     * Must be encoded with encodeURIComponent.
     */
    public String host;

    /**
     * Effective when transport type is ws, h2, or h2+ws.
     * Required and must not be empty.
     * Must start with "/".
     * May contain URL characters such as &, #, ?, as long as it is a valid URL path.
     * <p>
     * Must be encoded with encodeURIComponent.
     */
    public String path;

    /**
     * Encryption layer for cryptographic security of Trojan traffic.
     * Optional; defaults to "none" (no extra encryption). Must not be empty.
     * <p>
     * Must be encoded with encodeURIComponent.
     * <p>
     * When using Shadowsocks encryption, the format is:
     * <p>
     * ss;method:password
     * <p>
     * where "ss" is literal and "method" must be one of:
     * <p>
     * aes-128-gcm
     * aes-256-gcm
     * chacha20-ietf-poly1305
     */
    public String encryption;

    /**
     * Additional plugin options (reserved field).
     * Optional, but must not be empty.
     */
    // not used in NB4A
    public String plugin;

    // ---

    public Boolean allowInsecure;

    @Override
    public void initializeDefaultValues() {
        super.initializeDefaultValues();

        if (password == null) password = "";
        if (sni == null) sni = "";
        if (JavaUtil.isNullOrBlank(type)) type = "original";
        if (host == null) host = "";
        if (path == null) path = "";
        if (JavaUtil.isNullOrBlank(encryption)) encryption = "none";
        if (plugin == null) plugin = "";
        if (allowInsecure == null) allowInsecure = false;
    }

    @Override
    public void serialize(ByteBufferOutput output) {
        output.writeInt(1);
        super.serialize(output);
        output.writeString(password);
        output.writeString(sni);
        output.writeString(type);
        //noinspection SwitchStatementWithTooFewBranches
        switch (type) {
            case "ws": {
                output.writeString(host);
                output.writeString(path);
                break;
            }
        }
        output.writeString(encryption);
        output.writeString(plugin);
        output.writeBoolean(allowInsecure);
    }

    @Override
    public void deserialize(ByteBufferInput input) {
        int version = input.readInt();
        super.deserialize(input);

        password = input.readString();
        sni = input.readString();
        type = input.readString();
        //noinspection SwitchStatementWithTooFewBranches
        switch (type) {
            case "ws": {
                host = input.readString();
                path = input.readString();
                break;
            }
        }
        encryption = input.readString();
        plugin = input.readString();
        if (version >= 1) {
            allowInsecure = input.readBoolean();
        }
    }

    @Override
    public void applyFeatureSettings(AbstractBean other) {
        super.applyFeatureSettings(other);
        if (!(other instanceof TrojanGoBean)) return;
        TrojanGoBean bean = (TrojanGoBean) other;
        if (Boolean.TRUE.equals(allowInsecure)) {
            bean.allowInsecure = true;
        }
    }

    @NotNull
    @Override
    public TrojanGoBean clone() {
        return KryoConverters.deserialize(new TrojanGoBean(), KryoConverters.serialize(this));
    }

    public static final Creator<TrojanGoBean> CREATOR = new CREATOR<TrojanGoBean>() {
        @NonNull
        @Override
        public TrojanGoBean newInstance() {
            return new TrojanGoBean();
        }

        @Override
        public TrojanGoBean[] newArray(int size) {
            return new TrojanGoBean[size];
        }
    };
}
