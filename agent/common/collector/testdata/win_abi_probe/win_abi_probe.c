/*
 * WIN-NATIVE-PREP-02: Independent installed Windows SDK ABI probe for
 * MIB_IF_ROW2, MIB_IF_TABLE2, all 8 InterfaceAndOperStatusFlags bitfields, and
 * IF_TYPE_* constants.
 *
 * Design rules:
 * - Derives all layout, alignment, stride, and bitfield facts solely from the
 *   installed Windows SDK headers (<winsock2.h>, <ws2tcpip.h>, <iphlpapi.h>,
 *   <netioapi.h>) and native C compiler.
 * - Contains NO copied Go struct offsets, NO hardcoded expected sizes, and NO
 *   fabricated bitfield byte literals.
 * - Does NOT apply offsetof() to bitfield members; sets each bitfield member
 *   on a zero-initialized MIB_IF_ROW2 and inspects the object representation
 *   at offsetof(MIB_IF_ROW2, InterfaceAndOperStatusFlags).
 */

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <netioapi.h>

#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#ifdef _MSC_VER
#pragma comment(lib, "iphlpapi.lib")
#endif

#if defined(__cplusplus)
#define PROBE_ALIGNOF(t) alignof(t)
#elif defined(_MSC_VER)
#define PROBE_ALIGNOF(t) __alignof(t)
#else
#define PROBE_ALIGNOF(t) _Alignof(t)
#endif

static void probe_flag_bit(const char *name, const unsigned char *bytes, size_t len, int is_last) {
    size_t i;
    size_t byte_offset = 0;
    unsigned int mask = 0;
    int nonzero_bytes = 0;
    int popcount = 0;
    int bit_index = -1;
    int b;

    for (i = 0; i < len; i++) {
        if (bytes[i] != 0) {
            if (nonzero_bytes == 0) {
                byte_offset = i;
                mask = (unsigned int)bytes[i];
            }
            nonzero_bytes++;
        }
    }
    if (nonzero_bytes == 1) {
        for (b = 0; b < 8; b++) {
            if ((mask & (1u << b)) != 0u) {
                popcount++;
                bit_index = b;
            }
        }
        if (popcount != 1) {
            bit_index = -1;
        }
    }

    printf("      {\"name\":\"%s\",\"byte_offset\":%llu,\"mask\":%u,\"bit_index\":%d,\"nonzero_bytes\":%d,\"popcount\":%d}%s\n",
           name,
           (unsigned long long)byte_offset,
           mask,
           bit_index,
           nonzero_bytes,
           popcount,
           is_last ? "" : ",");
}

#define PROBE_FLAG_MEMBER(member, is_last)                                     \
    do {                                                                       \
        MIB_IF_ROW2 flag_row;                                                  \
        const unsigned char *flag_bytes;                                       \
        memset(&flag_row, 0, sizeof(flag_row));                                \
        flag_row.InterfaceAndOperStatusFlags.member = 1;                       \
        flag_bytes = ((const unsigned char *)&flag_row) +                      \
                     offsetof(MIB_IF_ROW2, InterfaceAndOperStatusFlags);       \
        probe_flag_bit(#member, flag_bytes,                                    \
                       sizeof(flag_row.InterfaceAndOperStatusFlags), is_last); \
    } while (0)

#define EMIT_ROW_FIELD(field, is_last)                                         \
    printf("      {\"name\":\"%s\",\"offset\":%llu,\"size\":%llu}%s\n",        \
           #field,                                                             \
           (unsigned long long)offsetof(MIB_IF_ROW2, field),                   \
           (unsigned long long)sizeof(dummy_row.field),                        \
           (is_last) ? "" : ",")

int main(void) {
    MIB_IF_ROW2 dummy_row;
    MIB_IF_TABLE2 tbl_sample;
    MIB_IF_ROW2 two_rows[2];
    size_t row0_offset_ptr;
    size_t row_stride_ptr;

    typedef NETIO_STATUS (WINAPI *probe_get_if_table2_fn)(PMIB_IF_TABLE2 *);
    typedef VOID (WINAPI *probe_free_mib_table_fn)(PVOID);
    probe_get_if_table2_fn fn_get = GetIfTable2;
    probe_free_mib_table_fn fn_free = FreeMibTable;
    (void)fn_get;
    (void)fn_free;

    memset(&dummy_row, 0, sizeof(dummy_row));
    memset(&tbl_sample, 0, sizeof(tbl_sample));
    memset(two_rows, 0, sizeof(two_rows));

    row0_offset_ptr = (size_t)((const unsigned char *)&tbl_sample.Table[0] - (const unsigned char *)&tbl_sample);
    row_stride_ptr = (size_t)((const unsigned char *)&two_rows[1] - (const unsigned char *)&two_rows[0]);

    printf("{\n");
    printf("  \"probe_version\": \"win-native-prep-02-v1\",\n");
    printf("  \"pointer_size\": %llu,\n", (unsigned long long)sizeof(void *));
#if defined(_M_AMD64) || defined(_M_X64) || defined(__x86_64__)
    printf("  \"target_arch\": \"amd64\",\n");
#elif defined(_M_IX86) || defined(__i386__)
    printf("  \"target_arch\": \"x86\",\n");
#else
    printf("  \"target_arch\": \"unknown\",\n");
#endif
#if defined(_MSC_VER)
    printf("  \"compiler\": \"msvc\",\n");
    printf("  \"msc_ver\": %d,\n", (int)_MSC_VER);
#ifdef _MSC_FULL_VER
    printf("  \"msc_full_ver\": %llu,\n", (unsigned long long)_MSC_FULL_VER);
#else
    printf("  \"msc_full_ver\": 0,\n");
#endif
#elif defined(__clang__)
    printf("  \"compiler\": \"clang\",\n");
    printf("  \"msc_ver\": 0,\n");
    printf("  \"msc_full_ver\": 0,\n");
#elif defined(__GNUC__)
    printf("  \"compiler\": \"gcc\",\n");
    printf("  \"msc_ver\": 0,\n");
    printf("  \"msc_full_ver\": 0,\n");
#else
    printf("  \"compiler\": \"unknown\",\n");
    printf("  \"msc_ver\": 0,\n");
    printf("  \"msc_full_ver\": 0,\n");
#endif
#ifdef NTDDI_VERSION
    printf("  \"ntddi_version\": %lu,\n", (unsigned long)NTDDI_VERSION);
#else
    printf("  \"ntddi_version\": 0,\n");
#endif
#ifdef _WIN32_WINNT
    printf("  \"win32_winnt\": %lu,\n", (unsigned long)_WIN32_WINNT);
#else
    printf("  \"win32_winnt\": 0,\n");
#endif
    printf("  \"api_signatures\": {\n");
    printf("    \"netio_status_size\": %llu,\n", (unsigned long long)sizeof(NETIO_STATUS));
    printf("    \"pmib_if_table2_ptr_size\": %llu\n", (unsigned long long)sizeof(PMIB_IF_TABLE2));
    printf("  },\n");
    printf("  \"mib_if_table2\": {\n");
    printf("    \"size\": %llu,\n", (unsigned long long)sizeof(MIB_IF_TABLE2));
    printf("    \"align\": %llu,\n", (unsigned long long)PROBE_ALIGNOF(MIB_IF_TABLE2));
    printf("    \"num_entries_offset\": %llu,\n", (unsigned long long)offsetof(MIB_IF_TABLE2, NumEntries));
    printf("    \"num_entries_size\": %llu,\n", (unsigned long long)sizeof(tbl_sample.NumEntries));
    printf("    \"table_offset\": %llu,\n", (unsigned long long)offsetof(MIB_IF_TABLE2, Table));
    printf("    \"row0_offset_ptr\": %llu,\n", (unsigned long long)row0_offset_ptr);
    printf("    \"row_stride_ptr\": %llu\n", (unsigned long long)row_stride_ptr);
    printf("  },\n");
    printf("  \"mib_if_row2\": {\n");
    printf("    \"size\": %llu,\n", (unsigned long long)sizeof(MIB_IF_ROW2));
    printf("    \"align\": %llu,\n", (unsigned long long)PROBE_ALIGNOF(MIB_IF_ROW2));
    printf("    \"fields\": [\n");
    EMIT_ROW_FIELD(InterfaceLuid, 0);
    EMIT_ROW_FIELD(InterfaceIndex, 0);
    EMIT_ROW_FIELD(InterfaceGuid, 0);
    EMIT_ROW_FIELD(Alias, 0);
    EMIT_ROW_FIELD(Description, 0);
    EMIT_ROW_FIELD(PhysicalAddressLength, 0);
    EMIT_ROW_FIELD(PhysicalAddress, 0);
    EMIT_ROW_FIELD(PermanentPhysicalAddress, 0);
    EMIT_ROW_FIELD(Mtu, 0);
    EMIT_ROW_FIELD(Type, 0);
    EMIT_ROW_FIELD(TunnelType, 0);
    EMIT_ROW_FIELD(MediaType, 0);
    EMIT_ROW_FIELD(PhysicalMediumType, 0);
    EMIT_ROW_FIELD(AccessType, 0);
    EMIT_ROW_FIELD(DirectionType, 0);
    EMIT_ROW_FIELD(InterfaceAndOperStatusFlags, 0);
    EMIT_ROW_FIELD(OperStatus, 0);
    EMIT_ROW_FIELD(AdminStatus, 0);
    EMIT_ROW_FIELD(MediaConnectState, 0);
    EMIT_ROW_FIELD(NetworkGuid, 0);
    EMIT_ROW_FIELD(ConnectionType, 0);
    EMIT_ROW_FIELD(TransmitLinkSpeed, 0);
    EMIT_ROW_FIELD(ReceiveLinkSpeed, 0);
    EMIT_ROW_FIELD(InOctets, 0);
    EMIT_ROW_FIELD(InUcastPkts, 0);
    EMIT_ROW_FIELD(InNUcastPkts, 0);
    EMIT_ROW_FIELD(InDiscards, 0);
    EMIT_ROW_FIELD(InErrors, 0);
    EMIT_ROW_FIELD(InUnknownProtos, 0);
    EMIT_ROW_FIELD(InUcastOctets, 0);
    EMIT_ROW_FIELD(InMulticastOctets, 0);
    EMIT_ROW_FIELD(InBroadcastOctets, 0);
    EMIT_ROW_FIELD(OutOctets, 0);
    EMIT_ROW_FIELD(OutUcastPkts, 0);
    EMIT_ROW_FIELD(OutNUcastPkts, 0);
    EMIT_ROW_FIELD(OutDiscards, 0);
    EMIT_ROW_FIELD(OutErrors, 0);
    EMIT_ROW_FIELD(OutUcastOctets, 0);
    EMIT_ROW_FIELD(OutMulticastOctets, 0);
    EMIT_ROW_FIELD(OutBroadcastOctets, 0);
    EMIT_ROW_FIELD(OutQLen, 1);
    printf("    ]\n");
    printf("  },\n");
    printf("  \"flags_field\": {\n");
    printf("    \"offset\": %llu,\n", (unsigned long long)offsetof(MIB_IF_ROW2, InterfaceAndOperStatusFlags));
    printf("    \"size\": %llu,\n", (unsigned long long)sizeof(dummy_row.InterfaceAndOperStatusFlags));
    printf("    \"members\": [\n");
    PROBE_FLAG_MEMBER(HardwareInterface, 0);
    PROBE_FLAG_MEMBER(FilterInterface, 0);
    PROBE_FLAG_MEMBER(ConnectorPresent, 0);
    PROBE_FLAG_MEMBER(NotAuthenticated, 0);
    PROBE_FLAG_MEMBER(NotMediaConnected, 0);
    PROBE_FLAG_MEMBER(Paused, 0);
    PROBE_FLAG_MEMBER(LowPower, 0);
    PROBE_FLAG_MEMBER(EndPointInterface, 1);
    printf("    ]\n");
    printf("  },\n");
    printf("  \"constants\": {\n");
    printf("    \"IF_TYPE_OTHER\": %u,\n", (unsigned int)IF_TYPE_OTHER);
    printf("    \"IF_TYPE_ETHERNET_CSMACD\": %u,\n", (unsigned int)IF_TYPE_ETHERNET_CSMACD);
    printf("    \"IF_TYPE_PPP\": %u,\n", (unsigned int)IF_TYPE_PPP);
    printf("    \"IF_TYPE_SOFTWARE_LOOPBACK\": %u,\n", (unsigned int)IF_TYPE_SOFTWARE_LOOPBACK);
    printf("    \"IF_TYPE_IEEE80211\": %u,\n", (unsigned int)IF_TYPE_IEEE80211);
    printf("    \"IF_TYPE_TUNNEL\": %u\n", (unsigned int)IF_TYPE_TUNNEL);
    printf("  }\n");
    printf("}\n");

    return 0;
}
