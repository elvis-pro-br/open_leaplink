// Portado do DiPlay/xcertplay (GPL-3.0); origem: shared/src/main/jni/local_hotspot_radio.c.
// Read only the caller-selected AP interface. No shell, netlink, privilege elevation or setters.
#include <jni.h>
#include <errno.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <linux/wireless.h>

JNIEXPORT jintArray JNICALL Java_com_leaplink_app_transport_usb_carplay_wireless_LegacyHotspotNative_query(JNIEnv *env, jobject self, jstring interface_name) {
    (void) self;
    jint values[3] = { EINVAL, 0, 0 };
    if (interface_name == NULL) goto result;
    const char *name = (*env)->GetStringUTFChars(env, interface_name, NULL);
    if (name == NULL) return NULL;
    const size_t length = strlen(name);
    if (length > 0 && length < IFNAMSIZ) {
        int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (fd < 0) values[0] = errno;
        else {
            struct iwreq request;
            memset(&request, 0, sizeof(request));
            memcpy(request.ifr_name, name, length);
            if (ioctl(fd, SIOCGIWFREQ, &request) == 0) {
                values[0] = 0;
                values[1] = request.u.freq.m;
                values[2] = request.u.freq.e;
            } else values[0] = errno;
            close(fd);
        }
    }
    (*env)->ReleaseStringUTFChars(env, interface_name, name);
result:;
    jintArray result_array = (*env)->NewIntArray(env, 3);
    if (result_array != NULL) (*env)->SetIntArrayRegion(env, result_array, 0, 3, values);
    return result_array;
}

// LeapLink: a frequência pelo nl80211 (NL80211_CMD_GET_INTERFACE → NL80211_ATTR_WIPHY_FREQ),
// para drivers que não respondem SIOCGIWFREQ (o C10 devolve errno 95). Só leitura; a política
// do Android pode recusar o socket genérico a apps — o erro volta em values[0].
#include <linux/netlink.h>
#include <linux/genetlink.h>
#include <net/if.h>
#include <stdint.h>

#define LL_NL80211_CMD_GET_INTERFACE 5
#define LL_NL80211_ATTR_IFINDEX 3
#define LL_NL80211_ATTR_WIPHY_FREQ 38
#define LL_NLA_ALIGN(len) (((len) + 3) & ~3)

struct ll_nl_request {
    struct nlmsghdr header;
    struct genlmsghdr genl;
    char attributes[64];
};

static int ll_put_attr(char *buffer, int offset, uint16_t type, const void *data, uint16_t length) {
    struct nlattr *attr = (struct nlattr *) (buffer + offset);
    attr->nla_type = type;
    attr->nla_len = (uint16_t) (NLA_HDRLEN + length);
    memcpy(buffer + offset + NLA_HDRLEN, data, length);
    return offset + LL_NLA_ALIGN(attr->nla_len);
}

static int ll_send(int fd, uint16_t family, uint8_t command, uint16_t attr_type, const void *data, uint16_t length, uint32_t seq) {
    struct ll_nl_request request;
    memset(&request, 0, sizeof(request));
    int attrs = ll_put_attr(request.attributes, 0, attr_type, data, length);
    request.header.nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN) + attrs;
    request.header.nlmsg_type = family;
    request.header.nlmsg_flags = NLM_F_REQUEST;
    request.header.nlmsg_seq = seq;
    request.genl.cmd = command;
    request.genl.version = 1;
    struct sockaddr_nl kernel;
    memset(&kernel, 0, sizeof(kernel));
    kernel.nl_family = AF_NETLINK;
    return sendto(fd, &request, request.header.nlmsg_len, 0, (struct sockaddr *) &kernel, sizeof(kernel)) < 0 ? errno : 0;
}

/** Procura [wanted] nos atributos da primeira resposta; devolve o deslocamento do valor ou -errno. */
static int ll_receive(int fd, char *buffer, int size, uint16_t wanted, int *value_offset, int *value_length) {
    int received = (int) recv(fd, buffer, size, 0);
    if (received < 0) return -errno;
    struct nlmsghdr *header = (struct nlmsghdr *) buffer;
    if (!NLMSG_OK(header, (unsigned) received)) return -EBADMSG;
    if (header->nlmsg_type == NLMSG_ERROR) {
        struct nlmsgerr *error = (struct nlmsgerr *) NLMSG_DATA(header);
        return error->error != 0 ? error->error : -ENODATA;
    }
    int offset = NLMSG_HDRLEN + GENL_HDRLEN;
    while (offset + NLA_HDRLEN <= (int) header->nlmsg_len) {
        struct nlattr *attr = (struct nlattr *) (buffer + offset);
        if (attr->nla_len < NLA_HDRLEN || offset + attr->nla_len > (int) header->nlmsg_len) break;
        if ((attr->nla_type & NLA_TYPE_MASK) == wanted) {
            *value_offset = offset + NLA_HDRLEN;
            *value_length = attr->nla_len - NLA_HDRLEN;
            return 0;
        }
        offset += LL_NLA_ALIGN(attr->nla_len);
    }
    return -ENOENT;
}

JNIEXPORT jintArray JNICALL Java_com_leaplink_app_transport_usb_carplay_wireless_LegacyHotspotNative_queryNl80211(JNIEnv *env, jobject self, jstring interface_name) {
    (void) self;
    jint values[2] = { EINVAL, 0 };
    const char *name = interface_name == NULL ? NULL : (*env)->GetStringUTFChars(env, interface_name, NULL);
    if (name != NULL) {
        unsigned int index = if_nametoindex(name);
        (*env)->ReleaseStringUTFChars(env, interface_name, name);
        if (index == 0) values[0] = errno ? errno : ENODEV;
        else {
            int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_GENERIC);
            if (fd < 0) values[0] = errno;
            else {
                struct timeval timeout = { 0, 300000 };
                setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
                char buffer[4096];
                int at = 0, length = 0;
                int status = ll_send(fd, GENL_ID_CTRL, CTRL_CMD_GETFAMILY, CTRL_ATTR_FAMILY_NAME, "nl80211", 8, 1);
                if (status == 0) status = -ll_receive(fd, buffer, sizeof(buffer), CTRL_ATTR_FAMILY_ID, &at, &length);
                if (status == 0 && length >= 2) {
                    uint16_t family;
                    memcpy(&family, buffer + at, sizeof(family));
                    uint32_t ifindex = index;
                    status = ll_send(fd, family, LL_NL80211_CMD_GET_INTERFACE, LL_NL80211_ATTR_IFINDEX, &ifindex, sizeof(ifindex), 2);
                    if (status == 0) status = -ll_receive(fd, buffer, sizeof(buffer), LL_NL80211_ATTR_WIPHY_FREQ, &at, &length);
                    if (status == 0 && length >= 4) {
                        uint32_t frequency;
                        memcpy(&frequency, buffer + at, sizeof(frequency));
                        values[0] = 0;
                        values[1] = (jint) frequency;
                    } else values[0] = status != 0 ? status : ENODATA;
                } else values[0] = status != 0 ? status : ENODATA;
                close(fd);
            }
        }
    }
    jintArray result = (*env)->NewIntArray(env, 2);
    if (result != NULL) (*env)->SetIntArrayRegion(env, result, 0, 2, values);
    return result;
}
