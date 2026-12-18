/* The audio device, in C, so that nothing managed is on its real-time thread.
 *
 * WHAT THIS FILE IS FOR. The render callback used to be a Kotlin lambda
 * whose first instruction was `refCon?.asStableRef<CoreAudioSink>()?.get()`, which made the device's
 * real-time thread a Kotlin mutator: the garbage collector had to stop it at a safepoint, thirteen
 * long-lived objects and up to five transient cinterop views were on that path, and worst measured
 * stop-the-world pauses on the development machine were 63 to 256 microseconds against a 10.67
 * millisecond period. The claim being fixed is not "audio glitches"; it is "the deadline depends on a
 * pause nobody has bounded". After this file, the callback is a `static` C function, its `ref` is a
 * plain struct pointer with no reference counting of any kind, and its exact external call set is
 * `mach_absolute_time`, `kprt_render_into` and `kprt_sink_note_span`. `scripts/render-audit.sh`
 * proves that from the object's own symbol table rather than from this paragraph.
 *
 * WHY THE WHOLE DEVICE LIFECYCLE MOVED AND NOT JUST THE CALLBACK. Because a Kotlin object that owned
 * the `AudioUnit` would still have to be reachable from the callback to be of any use, and the moment
 * it is reachable the `StableRef` is back. So create, negotiate, set the format, install the
 * callback, initialise, start, stop, pause and dispose are all here, and `CoreAudioSink` in
 * `kiteplayer-output` is a thin owner of two opaque handles that never touches an `AudioUnit`.
 *
 * PLATFORM. macOS uses DefaultOutput and iOS uses RemoteIO; both install this same callback body.
 * The iOS owner acquires an activated AVAudioSession before it creates this sink, so session policy
 * stays off the callback thread and outside this C boundary. tvOS, watchOS and every non-Apple target
 * still compile the entry points below as refusals, so an unsupported target gets a runtime verdict
 * rather than a missing symbol at link time.
 *
 * TRANSACTIONAL OPEN, which is defect D23 moved into C. Every failure path in `kprt_sink_create`
 * disposes precisely what it had created and returns a verdict, so a refused open leaves nothing
 * behind and the same sink object can be opened again.
 */

#include "kite_rt.h"

/* Needed by BOTH branches below, which is why it is here rather than inside the supported-Apple
 * one. Measured: with this include inside the guard, unsupported targets failed with nine "use of
 * undeclared identifier 'NULL'" errors, because `kite_rt.h` includes only <stdint.h> and the active
 * branch got NULL for free from AudioToolbox. Compiling one target would never have shown it. */
#include <stddef.h>

#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif

/* iOS and tvOS reach the output through RemoteIO, where the audio session owns the route. */
#if defined(__APPLE__) && ((defined(TARGET_OS_IOS) && TARGET_OS_IOS) || (defined(TARGET_OS_TV) && TARGET_OS_TV))
#define KPRT_REMOTE_IO 1
#else
#define KPRT_REMOTE_IO 0
#endif

#if defined(__APPLE__) && ((defined(TARGET_OS_OSX) && TARGET_OS_OSX) || KPRT_REMOTE_IO)

#include "kite_rt_sink_internal.h"

#include <AudioToolbox/AudioToolbox.h>
#include <mach/mach_time.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

/* The longest route latency the sink believes. AirPlay reports about two seconds; a figure far
 * above that is a broken report, and following it would hold the picture back by as much. */
#define KPRT_MAX_OUTPUT_LATENCY_NANOS 10000000000LL

/* The output bus of an output unit. Fixed by CoreAudio, not a choice. */
#define KPRT_OUTPUT_BUS 0u

/* What CoreAudio typically asks for at 48 kHz on this platform.
 *
 * Reported as the device's period so the engine can size its ring before the device has asked even
 * once. Being wrong here is harmless by construction: the ring is sized at the larger of a multiple
 * of this and the engine's own buffer duration, and `kprt_ring_render` serves any frame count it is
 * given. Reading the true value would mean querying the HAL device behind the unit, which is more
 * surface than the number is worth. */
#define KPRT_DEFAULT_DEVICE_BUFFER_FRAMES 512

/* Channels this sink will accept. Both Apple output units take interleaved 32 bit
 * float, and above stereo the layout is DECLARED rather than assumed: each count from one to
 * eight carries the tag whose speaker order matches FFmpeg's own for that count, so the engine's
 * interleave reaches the right speakers without a remap. See `kprt_layout_tag_for`, which replaced
 * the old rule of tagging EVERY count above two as MPEG 5.1 A. A count above eight is taken as
 * eight: the first eight channels of a layout with height speakers are its 7.1 bed.
 *
 * This is the CEILING, not the answer. The DEVICE bounds it further at create time, twice: by its
 * channel count, because the input scope accepts a width the hardware does not have and reports
 * success, and by the speakers its layout names, because a device with eight channels set up as
 * stereo plays only two of them. See `kprt_sink_bound_channels`. */
#define KPRT_MIN_CHANNELS 1
#define KPRT_MAX_CHANNELS 8

/* How many channels the DEVICE behind this unit actually has.
 *
 * The output scope of the output bus is the hardware side, so this is the route's own answer
 * rather than the caller's wish. It has to be asked, because the input scope ACCEPTS a format the
 * hardware cannot carry: setting six channels on a two channel device returns noErr and then plays
 * the first two, which is a movie losing its centre channel and with it every line of dialogue,
 * reported as "only part of the audio is playing" (owner report 2026-08-23). Zero means the unit
 * would not say, and the caller then keeps its own count rather than trusting a number nobody gave. */
static int32_t kprt_device_channels(AudioComponentInstance instance)
{
    AudioStreamBasicDescription hardware;
    UInt32 size = (UInt32)sizeof(hardware);
    memset(&hardware, 0, sizeof(hardware));
    if (AudioUnitGetProperty(instance, kAudioUnitProperty_StreamFormat,
                             kAudioUnitScope_Output, KPRT_OUTPUT_BUS,
                             &hardware, &size) != noErr) {
        return 0;
    }
    return (int32_t)hardware.mChannelsPerFrame;
}

/* How many of a layout's channels name a speaker.
 *
 * A tag names every channel it counts, a bitmap names one speaker per bit, and a list of
 * descriptions names a channel unless its label is unknown, unused or a plain channel number. An
 * audio interface with eight line outputs answers eight channels and no speaker; an HDMI receiver
 * that Audio MIDI Setup holds as stereo answers eight channels and two speakers. */
int32_t kprt_layout_speakers(const struct AudioChannelLayout *layout, uint32_t size)
{
    const uint32_t header = (uint32_t)offsetof(AudioChannelLayout, mChannelDescriptions);
    AudioChannelLayoutTag tag;
    uint32_t count, held, i;
    int32_t named = 0;

    if (layout == NULL || size < header)
        return -1;
    tag = layout->mChannelLayoutTag;
    if (tag == kAudioChannelLayoutTag_UseChannelBitmap) {
        uint32_t bits = (uint32_t)layout->mChannelBitmap;
        for (; bits != 0; bits &= bits - 1)
            named++;
        return named;
    }
    if (tag != kAudioChannelLayoutTag_UseChannelDescriptions) {
        if ((tag & 0xFFFF0000u) == kAudioChannelLayoutTag_DiscreteInOrder ||
            (tag & 0xFFFF0000u) == kAudioChannelLayoutTag_Unknown)
            return 0;
        return (int32_t)(tag & 0xFFFFu);
    }
    /* Never read a description the answer did not hold, whatever its count claims. */
    held = (size - header) / (uint32_t)sizeof(AudioChannelDescription);
    count = layout->mNumberChannelDescriptions < held ? layout->mNumberChannelDescriptions : held;
    for (i = 0; i < count; i++) {
        AudioChannelLabel label = layout->mChannelDescriptions[i].mChannelLabel;
        if (label == kAudioChannelLabel_Unknown || label == kAudioChannelLabel_Unused ||
            label == kAudioChannelLabel_Discrete || (label & 0xFFFF0000u) == kAudioChannelLabel_Discrete_0)
            continue;
        named++;
    }
    return named;
}

/* The speakers the DEVICE behind this unit is set up with, or -1 when the unit does not say.
 *
 * The output scope's layout is the device's preferred one, which on a Mac is what Audio MIDI Setup
 * shows under Configure Speakers. mpv reads the same property for the same reason. */
static int32_t kprt_device_speakers(AudioComponentInstance instance)
{
    /* Room for a layout of 64 described channels, on the stack: more than any device names. */
    union {
        AudioChannelLayout layout;
        uint8_t bytes[offsetof(AudioChannelLayout, mChannelDescriptions) +
                      64 * sizeof(AudioChannelDescription)];
    } answer;
    UInt32 size = (UInt32)sizeof(answer);

    memset(&answer, 0, sizeof(answer));
    if (AudioUnitGetProperty(instance, kAudioUnitProperty_AudioChannelLayout,
                             kAudioUnitScope_Output, KPRT_OUTPUT_BUS,
                             &answer, &size) != noErr) {
        return -1;
    }
    return kprt_layout_speakers(&answer.layout, (uint32_t)size);
}

/* The channel count to open with: what was asked, inside the ceiling, bounded by the device.
 *
 * `device_channels` is zero when the unit would not say, and `speakers` is negative when it named
 * no layout; each then bounds nothing. A device that names fewer speakers than it has channels is
 * opened at its speakers, and never below stereo while it has two channels: a layout of unnamed
 * channels still plays its first pair, which is where the system puts stereo. */
int32_t kprt_sink_bound_channels(int32_t requested, int32_t device_channels, int32_t speakers)
{
    int32_t accepted = requested;

    if (accepted < KPRT_MIN_CHANNELS)
        accepted = KPRT_MIN_CHANNELS;
    if (accepted > KPRT_MAX_CHANNELS)
        accepted = KPRT_MAX_CHANNELS;
    if (device_channels > 0 && device_channels < accepted)
        accepted = device_channels;
    if (speakers >= 0 && speakers < accepted) {
        int32_t floor = accepted < 2 ? accepted : 2;
        accepted = speakers > floor ? speakers : floor;
    }
    return accepted;
}

static void report_status(int32_t *out_os_status, OSStatus status)
{
    if (out_os_status != NULL)
        *out_os_status = (int32_t)status;
}

/* The CoreAudio layout tag for a channel count, and the native-order mask that tag IS.
 *
 * Every row is the tag whose speaker order matches FFmpeg's native order for that count, so the
 * engine's interleave reaches the right speakers with no remap. The mask is the same fact written
 * the way the engine's mixer reads it: one bit per speaker, channels in the order of those bits
 * from the lowest upward. Zero for a count with no answer, which is the caller's cue to key on the
 * count alone rather than on an order nobody agreed to.
 *
 *   1  FC                      2  FL FR
 *   3  FL FR LFE               4  FL FR BL BR
 *   5  FL FR FC BL BR          6  FL FR FC LFE BL BR
 *   7  FL FR FC LFE BC SL SR   8  FL FR FC LFE BL BR SL SR
 *
 * Seven and eight are the WAVE tags, because WAVE order is FFmpeg's order. MPEG 7.1 C carries the
 * same eight speakers with the side pair before the back pair.
 */
static AudioChannelLayoutTag kprt_layout_tag_for(int32_t channels, int64_t *out_mask)
{
    switch (channels) {
    case 1: *out_mask = 0x4;  return kAudioChannelLayoutTag_Mono;
    case 2: *out_mask = 0x3;  return kAudioChannelLayoutTag_Stereo;
    case 3: *out_mask = 0xB;  return kAudioChannelLayoutTag_DVD_4;
    case 4: *out_mask = 0x33; return kAudioChannelLayoutTag_Quadraphonic;
    case 5: *out_mask = 0x37; return kAudioChannelLayoutTag_MPEG_5_0_A;
    case 6: *out_mask = 0x3F; return kAudioChannelLayoutTag_MPEG_5_1_A;
    case 7: *out_mask = 0x70F; return kAudioChannelLayoutTag_WAVE_6_1;
    case 8: *out_mask = 0x63F; return kAudioChannelLayoutTag_WAVE_7_1;
    default: *out_mask = 0;   return 0;
    }
}

/* The REAL render granularity, asked of the unit instead of assumed. On both Apple
 * platforms MaximumFramesPerSlice is the upper bound of one render callback, which is exactly
 * what the engine sizes its ring against; the hardcoded 512 was only ever the common answer.
 * The default remains the fallback when the query refuses, keeping the old behaviour as the
 * floor rather than a lie. */
static int32_t kprt_query_device_frames(AudioComponentInstance instance)
{
    UInt32 frames = 0;
    UInt32 size = (UInt32)sizeof(frames);

    if (AudioUnitGetProperty(instance, kAudioUnitProperty_MaximumFramesPerSlice,
                             kAudioUnitScope_Global, 0, &frames, &size) == noErr &&
        frames > 0 && frames <= INT32_MAX)
        return (int32_t)frames;
    return KPRT_DEFAULT_DEVICE_BUFFER_FRAMES;
}

/* The tracking half: a stream-format or slice-size change (a route change lands as one)
 * re-queries the period on CoreAudio's notification thread. Relaxed atomic store; readers take
 * snapshots and nothing orders against it. */
static void kprt_format_listener(void *ref_con, AudioUnit unit, AudioUnitPropertyID property,
                                 AudioUnitScope scope, AudioUnitElement element)
{
    kprt_sink *sink = (kprt_sink *)ref_con;

    (void)property;
    (void)scope;
    (void)element;
    if (sink == NULL || unit == NULL)
        return;
    atomic_store_explicit(&sink->device_buffer_frames, kprt_query_device_frames(unit),
                          memory_order_relaxed);
}

/* ---- The real-time callback ----
 *
 * `static`, so it is not in the archive's exported set, is not named by `include/kite_rt.h`, is not
 * in the cinterop bindings and cannot be installed or called by Kotlin. That is the point of it.
 *
 * It validates and bounds the device-owned buffers, takes the entry tick, decides which host time is
 * meaningful, hands the accepted span to `kprt_render_into`, and closes the tick pair. Malformed
 * layouts are made deterministic silence in place. The object audit reads both this unit and
 * `kite_rt_render.c`; validation adds stores and bounded loops, never another callable symbol. */
static OSStatus kprt_render_cb(void *ref,
                               AudioUnitRenderActionFlags *action_flags,
                               const AudioTimeStamp *stamp,
                               UInt32 bus,
                               UInt32 frames,
                               AudioBufferList *data)
{
    kprt_sink *sink = (kprt_sink *)ref;
    uint64_t entered;
    uint64_t host_ticks;
    int32_t estimated;
    int32_t rendered;
    float *destination;
    volatile unsigned char *byte_destination;
    UInt32 buffer_index;
    UInt32 byte_index;
    UInt32 usable_frames;
    UInt32 bytes_per_frame;

    (void)bus;

    /* No StableRef, no reference counting, no null-safe chain through managed objects: a plain cast
     * of the pointer `kprt_sink_create` handed to CoreAudio. The sink outlives every callback
     * because `kprt_sink_destroy` disposes the unit before it frees the sink. */
    if (data == NULL) {
        if (action_flags != NULL)
            *action_flags |= kAudioUnitRenderAction_OutputIsSilence;
        return noErr;
    }

    /* The negotiated stream is exactly one packed interleaved buffer. If CoreAudio supplies another
     * layout, every non-null span is still safe to silence up to the byte size CoreAudio supplied.
     * Volatile byte stores keep the compiler from replacing this real-time fallback with a new
     * memset call; the shipped callback's audited call set therefore stays exact. */
    if (data->mNumberBuffers != 1) {
        if (action_flags != NULL)
            *action_flags |= kAudioUnitRenderAction_OutputIsSilence;
        for (buffer_index = 0; buffer_index < data->mNumberBuffers; buffer_index++) {
            byte_destination =
                (volatile unsigned char *)data->mBuffers[buffer_index].mData;
            if (byte_destination == NULL)
                continue;
            for (byte_index = 0;
                 byte_index < data->mBuffers[buffer_index].mDataByteSize;
                 byte_index++)
                byte_destination[byte_index] = 0;
        }
        return noErr;
    }

    destination = (float *)data->mBuffers[0].mData;
    if (destination == NULL || data->mBuffers[0].mDataByteSize == 0 || frames == 0) {
        if (action_flags != NULL)
            *action_flags |= kAudioUnitRenderAction_OutputIsSilence;
        /* A buffer we were handed is silenced before we refuse it. Nothing to silence when the
         * span is null or empty, which is why those two disjuncts share this guard; a zero-frame
         * request is the one that arrives WITH a writable buffer, and returning it untouched hands
         * the device back whatever the previous callback left there. The silence flag is advisory,
         * so a host that renders the buffer anyway repeats the last period of audio. Every other
         * refusal below already silences what it holds; this one now does too. */
        byte_destination = (volatile unsigned char *)data->mBuffers[0].mData;
        if (byte_destination != NULL) {
            for (byte_index = 0; byte_index < data->mBuffers[0].mDataByteSize; byte_index++)
                byte_destination[byte_index] = 0;
        }
        return noErr;
    }

    /* A null or malformed refCon cannot be rendered, but it must not return the device's previous
     * contents as noise. This path is unreachable for an installed unit and remains deterministic
     * for the host seam and for defensive callers. */
    if (sink == NULL || sink->channels <= 0) {
        if (action_flags != NULL)
            *action_flags |= kAudioUnitRenderAction_OutputIsSilence;
        byte_destination = (volatile unsigned char *)data->mBuffers[0].mData;
        for (byte_index = 0; byte_index < data->mBuffers[0].mDataByteSize; byte_index++)
            byte_destination[byte_index] = 0;
        return noErr;
    }

    /* A short byte size clamps the request to complete interleaved frames. If it cannot hold even
     * one frame, silence every byte that is safe to write and tell CoreAudio the result is silent.
     * No write can cross mDataByteSize. */
    bytes_per_frame = (UInt32)sink->channels * (UInt32)sizeof(float);
    usable_frames = data->mBuffers[0].mDataByteSize / bytes_per_frame;
    if (frames > usable_frames)
        frames = usable_frames;
    if (frames == 0) {
        if (action_flags != NULL)
            *action_flags |= kAudioUnitRenderAction_OutputIsSilence;
        byte_destination = (volatile unsigned char *)data->mBuffers[0].mData;
        for (byte_index = 0; byte_index < data->mBuffers[0].mDataByteSize; byte_index++)
            byte_destination[byte_index] = 0;
        return noErr;
    }

    entered = mach_absolute_time();

    /* CoreAudio says which fields of its timestamp mean anything. Reading a host time it did not
     * flag valid would anchor the audio clock to a number with no meaning, so the fallback is the
     * same clock read a moment earlier, and the substitution is counted.
     *
     * `mach_absolute_time` and not `AudioGetCurrentHostTime`: the former is the direct monotonic
     * clock on both supported targets. `tests/test_sink_timebase.c` measures the macOS conversion,
     * and keeping CoreAudio.framework off this path preserves the exact audited call set. */
    if (stamp != NULL && (stamp->mFlags & kAudioTimeStampHostTimeValid) != 0) {
        host_ticks = stamp->mHostTime;
        estimated = 0;
    } else {
        host_ticks = entered;
        estimated = 1;
    }

    rendered = kprt_render_into(sink, destination, (int32_t)frames, host_ticks, estimated);
    if (rendered == 0 && action_flags != NULL)
        *action_flags |= kAudioUnitRenderAction_OutputIsSilence;

    kprt_sink_note_span(sink, entered, mach_absolute_time());
    return noErr;
}

#if defined(KPRT_TESTING)
/* Compile-only host seam for malformed AudioBufferList fixtures.
 *
 * The allocation and structure translation live outside kprt_render_cb and outside every shipped
 * build. The callback still receives the real CoreAudio types and the host suite therefore tests
 * its actual guards, flag writes and byte bounds rather than a second rendering implementation. */
int32_t kprt_test_invoke_render_callback(kprt_sink *sink,
                                         uint32_t requested_frames,
                                         uint32_t buffer_count,
                                         const kprt_test_audio_buffer *buffers,
                                         int32_t host_time_valid,
                                         uint64_t host_ticks,
                                         uint32_t *action_flags)
{
    AudioBufferList *list;
    AudioTimeStamp stamp;
    AudioUnitRenderActionFlags native_flags = 0;
    size_t list_bytes;
    uint32_t i;
    OSStatus status;

    _Static_assert(KPRT_TEST_OUTPUT_IS_SILENCE == kAudioUnitRenderAction_OutputIsSilence,
                   "the host fixture's silence bit must be CoreAudio's silence bit");

    if (buffer_count > KPRT_TEST_MAX_AUDIO_BUFFERS ||
        (buffer_count != 0 && buffers == NULL))
        return -1;

    list_bytes = sizeof(AudioBufferList);
    if (buffer_count > 1)
        list_bytes += ((size_t)buffer_count - 1u) * sizeof(AudioBuffer);
    list = (AudioBufferList *)calloc(1, list_bytes);
    if (list == NULL)
        return -2;

    list->mNumberBuffers = (UInt32)buffer_count;
    for (i = 0; i < buffer_count; i++) {
        list->mBuffers[i].mData = buffers[i].data;
        list->mBuffers[i].mDataByteSize = (UInt32)buffers[i].byte_size;
        list->mBuffers[i].mNumberChannels = (UInt32)buffers[i].channels;
    }

    memset(&stamp, 0, sizeof(stamp));
    if (host_time_valid) {
        stamp.mFlags = kAudioTimeStampHostTimeValid;
        stamp.mHostTime = host_ticks;
    }
    if (action_flags != NULL)
        native_flags = (AudioUnitRenderActionFlags)*action_flags;

    status = kprt_render_cb(sink, action_flags != NULL ? &native_flags : NULL,
                            &stamp, KPRT_OUTPUT_BUS, (UInt32)requested_frames, list);
    if (action_flags != NULL)
        *action_flags = (uint32_t)native_flags;
    free(list);
    return (int32_t)status;
}
#endif

/* ---- Lifecycle ---- */

#if !KPRT_REMOTE_IO
/* The HALOutput component, which a sink bound to one device needs: DefaultOutput follows the system
 * default by itself, and would leave the named device the moment the default changed. A separate
 * function, so the DefaultOutput description stays one constant in the object, where
 * render-audit.sh pins it. */
__attribute__((noinline)) static AudioComponent kprt_hal_output_component(void)
{
    AudioComponentDescription description;
    memset(&description, 0, sizeof(description));
    description.componentType = kAudioUnitType_Output;
    description.componentSubType = kAudioUnitSubType_HALOutput;
    description.componentManufacturer = kAudioUnitManufacturer_Apple;
    return AudioComponentFindNext(NULL, &description);
}
#endif

/* Makes the output unit for `device_id` and binds it, with no format set and nothing started.
 *
 * Zero is the system default output: the DefaultOutput unit on macOS, which follows the default
 * device, and RemoteIO on iOS, where the audio session owns the route. Any other value is a macOS
 * AudioDeviceID. On a refusal nothing is left behind. */
static int32_t kprt_make_unit(uint32_t device_id, AudioComponentInstance *out_instance,
                              int32_t *out_os_status)
{
    AudioComponentDescription description;
    AudioComponent component;
    AudioComponentInstance instance = NULL;
    OSStatus status;

    memset(&description, 0, sizeof(description));
    description.componentType = kAudioUnitType_Output;
#if KPRT_REMOTE_IO
    /* The audio session owns the route on iOS, so there is no device to bind. */
    if (device_id != 0)
        return KPRT_SINK_BAD_ARGUMENT;
    description.componentSubType = kAudioUnitSubType_RemoteIO;
#else
    description.componentSubType = kAudioUnitSubType_DefaultOutput;
#endif
    description.componentManufacturer = kAudioUnitManufacturer_Apple;
#if KPRT_REMOTE_IO
    component = AudioComponentFindNext(NULL, &description);
#else
    component = device_id != 0 ? kprt_hal_output_component() : AudioComponentFindNext(NULL, &description);
#endif
    if (component == NULL)
        return KPRT_SINK_NO_COMPONENT;

    status = AudioComponentInstanceNew(component, &instance);
    if (status != noErr || instance == NULL) {
        report_status(out_os_status, status);
        return KPRT_SINK_INSTANCE_REFUSED;
    }

#if !KPRT_REMOTE_IO
    /* Bound before any format is set, so the formats and the channel queries are the named
     * device's. */
    if (device_id != 0) {
        AudioDeviceID device = (AudioDeviceID)device_id;
        status = AudioUnitSetProperty(instance, kAudioOutputUnitProperty_CurrentDevice,
                                      kAudioUnitScope_Global, 0, &device, (UInt32)sizeof(device));
        if (status != noErr) {
            AudioComponentInstanceDispose(instance);
            report_status(out_os_status, status);
            return KPRT_SINK_DEVICE_REFUSED;
        }
    }
#endif
    *out_instance = instance;
    return KPRT_SINK_OK;
}

int32_t kprt_sink_route_channels(uint32_t device_id, int32_t channels)
{
    AudioComponentInstance instance = NULL;
    int32_t answer;

    if (kprt_make_unit(device_id, &instance, NULL) != KPRT_SINK_OK)
        return 0;
    /* A unit made now, and not the one that plays: a playing DefaultOutput unit moves to a new
     * default device in its own time, and this one starts on it. */
    answer = kprt_sink_bound_channels(channels, kprt_device_channels(instance),
                                      kprt_device_speakers(instance));
    AudioComponentInstanceDispose(instance);
    return answer;
}

int32_t kprt_sink_create(int32_t sample_rate, int32_t channels, kprt_sink **out_sink,
                         kprt_sink_format *out_format, int32_t *out_os_status)
{
    return kprt_sink_create_on_device(0, sample_rate, channels, out_sink, out_format, out_os_status);
}

int32_t kprt_sink_create_on_device(uint32_t device_id, int32_t sample_rate, int32_t channels,
                                   kprt_sink **out_sink, kprt_sink_format *out_format,
                                   int32_t *out_os_status)
{
    AudioComponentInstance instance = NULL;
    AudioStreamBasicDescription asbd;
    AURenderCallbackStruct callback;
    mach_timebase_info_data_t timebase;
    kprt_sink *sink;
    OSStatus status;
    int32_t accepted_channels;
    int64_t layout_mask;
    UInt32 bytes_per_frame;

    report_status(out_os_status, 0);
    if (out_sink == NULL || out_format == NULL)
        return KPRT_SINK_BAD_ARGUMENT;
    *out_sink = NULL;
    memset(out_format, 0, sizeof(*out_format));

    accepted_channels = kprt_sink_bound_channels(channels, 0, -1);

    /* The sample rate is deliberately NOT validated here. A rate the device refuses must be refused
     * BY THE DEVICE, after the instance exists, because that is the window in which a half open used
     * to leave things behind, and `CoreAudioSinkTest` forces exactly that failure to prove the
     * cleanup path runs. Validating it early would delete the test's subject. */

    {
        int32_t verdict = kprt_make_unit(device_id, &instance, out_os_status);
        if (verdict != KPRT_SINK_OK)
            return verdict;
    }

    /* From here on every failure disposes the instance before returning. */

    /* The device bounds the accepted count. Asking is the whole point: the input scope would take
     * six channels on a two channel route without complaint, and the engine reads the accepted
     * count as permission to skip its downmix, so the surround content would simply never be
     * folded into the two speakers that exist. Bounding here instead makes the pipeline fold 5.1
     * to stereo through the matrix it already has and `ReferencePcmTest` already pins. A unit that
     * will not answer leaves the caller's count alone. */
    accepted_channels = kprt_sink_bound_channels(channels, kprt_device_channels(instance),
                                                 kprt_device_speakers(instance));

    sink = (kprt_sink *)calloc(1, sizeof(kprt_sink));
    if (sink == NULL) {
        AudioComponentInstanceDispose(instance);
        return KPRT_SINK_OUT_OF_MEMORY;
    }

    memset(&asbd, 0, sizeof(asbd));
    bytes_per_frame = (UInt32)accepted_channels * (UInt32)sizeof(float);
    asbd.mSampleRate = (Float64)sample_rate;
    asbd.mFormatID = kAudioFormatLinearPCM;
    asbd.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    asbd.mBitsPerChannel = 32;
    asbd.mChannelsPerFrame = (UInt32)accepted_channels;
    asbd.mFramesPerPacket = 1;
    asbd.mBytesPerFrame = bytes_per_frame;
    asbd.mBytesPerPacket = bytes_per_frame;
    status = AudioUnitSetProperty(instance, kAudioUnitProperty_StreamFormat,
                                  kAudioUnitScope_Input, KPRT_OUTPUT_BUS,
                                  &asbd, (UInt32)sizeof(asbd));
    /* Above stereo the speaker order is a CONTRACT, not a guess. The tag is chosen BY THE
     * CHANNEL COUNT now: declaring MPEG 5.1 A for three, four and five channels as well described
     * six speakers to a unit that had been given three, and the unit's refusal was thrown away
     * with a cast to void, so nothing anywhere knew which order was really in force (audit
     * 15.3.3). The verdict is kept and reported, so a caller that cannot be told an order keys on
     * the channel count instead of trusting one. */
    layout_mask = 0;
    if (status == noErr) {
        AudioChannelLayoutTag tag = kprt_layout_tag_for(accepted_channels, &layout_mask);
        if (tag != 0) {
            AudioChannelLayout layout;
            OSStatus layout_status;
            memset(&layout, 0, sizeof(layout));
            layout.mChannelLayoutTag = tag;
            layout_status = AudioUnitSetProperty(instance, kAudioUnitProperty_AudioChannelLayout,
                                                 kAudioUnitScope_Input, KPRT_OUTPUT_BUS,
                                                 &layout, (UInt32)sizeof(layout));
            /* Best effort still: a unit that refuses the layout plays anyway. What changed is that
             * the refusal is no longer silent. */
            if (layout_status != noErr)
                layout_mask = 0;
        }
    }
    if (status != noErr) {
        free(sink);
        AudioComponentInstanceDispose(instance);
        report_status(out_os_status, status);
        return KPRT_SINK_FORMAT_REFUSED;
    }

    /* Everything the callback reads is in place before the callback can be installed. The ring is
     * still NULL, which is a state the callback handles by zeroing its buffer, so even a device that
     * called immediately would produce silence rather than noise. */
    sink->sample_rate = sample_rate;
    sink->channels = accepted_channels;
    sink->channel_layout_mask = layout_mask;
    atomic_store_explicit(&sink->device_buffer_frames, kprt_query_device_frames(instance),
                          memory_order_relaxed);
    sink->unit = (void *)instance;
    atomic_store_explicit(&sink->ring, (kprt_ring *)NULL, memory_order_relaxed);

    memset(&timebase, 0, sizeof(timebase));
    if (mach_timebase_info(&timebase) != KERN_SUCCESS || timebase.denom == 0) {
        /* Never observed, and handled anyway. 1 over 1 makes the conversion the identity, which is
         * the least wrong fallback: it keeps the deadline on the host clock's own scale instead of
         * multiplying it by zero. This machine reports 125 over 3, not 1 over 1, which
         * `tests/test_sink_timebase.c` measures rather than assumes. */
        timebase.numer = 1;
        timebase.denom = 1;
    }
    sink->timebase_numer = timebase.numer;
    sink->timebase_denom = timebase.denom;

    memset(&callback, 0, sizeof(callback));
    callback.inputProc = kprt_render_cb;
    callback.inputProcRefCon = sink;
    status = AudioUnitSetProperty(instance, kAudioUnitProperty_SetRenderCallback,
                                  kAudioUnitScope_Input, KPRT_OUTPUT_BUS,
                                  &callback, (UInt32)sizeof(callback));
    if (status != noErr) {
        free(sink);
        AudioComponentInstanceDispose(instance);
        report_status(out_os_status, status);
        return KPRT_SINK_CALLBACK_REFUSED;
    }

    status = AudioUnitInitialize(instance);
    if (status != noErr) {
        free(sink);
        AudioComponentInstanceDispose(instance);
        report_status(out_os_status, status);
        return KPRT_SINK_INITIALIZE_REFUSED;
    }
    sink->initialized = 1;

    /* Best effort by design: a platform that refuses the listener still plays; it only keeps
     * the open-time period. Registered AFTER initialize so the first notification cannot see a
     * half-built sink. */
    (void)AudioUnitAddPropertyListener(instance, kAudioUnitProperty_StreamFormat,
                                       kprt_format_listener, sink);
    (void)AudioUnitAddPropertyListener(instance, kAudioUnitProperty_MaximumFramesPerSlice,
                                       kprt_format_listener, sink);

    out_format->sample_rate = sink->sample_rate;
    out_format->channels = sink->channels;
    out_format->channel_layout_mask = sink->channel_layout_mask;
    out_format->device_buffer_frames =
        atomic_load_explicit(&sink->device_buffer_frames, memory_order_relaxed);
    *out_sink = sink;
    return KPRT_SINK_OK;
}

int32_t kprt_sink_attach_ring(kprt_sink *sink, int32_t capacity_frames)
{
    kprt_ring *ring;

    if (sink == NULL)
        return KPRT_SINK_BAD_ARGUMENT;
    if (atomic_load_explicit(&sink->ring, memory_order_relaxed) != NULL)
        return KPRT_SINK_ALREADY_HAS_RING;

    ring = kprt_ring_create(sink->sample_rate, sink->channels, capacity_frames);
    if (ring == NULL)
        return KPRT_SINK_RING_REFUSED;

    sink->owns_ring = 1;
    /* Release, paired with the acquire in `kprt_render_into`. Without it a callback could see the
     * pointer before the zeroed sample block, and would read whatever `malloc` last held there. */
    atomic_store_explicit(&sink->ring, ring, memory_order_release);
    return KPRT_SINK_OK;
}

kprt_ring *kprt_sink_ring(const kprt_sink *sink)
{
    if (sink == NULL)
        return NULL;
    return atomic_load_explicit(&sink->ring, memory_order_acquire);
}

int32_t kprt_sink_start(kprt_sink *sink, int32_t *out_os_status)
{
    OSStatus status;

    report_status(out_os_status, 0);
    if (sink == NULL || sink->unit == NULL)
        return KPRT_SINK_BAD_ARGUMENT;
    if (atomic_load_explicit(&sink->running, memory_order_relaxed))
        return KPRT_SINK_OK;

    /* The period can have moved while stopped (a route change with no format
     * notification delivered); one relaxed re-query at every start keeps it honest. */
    atomic_store_explicit(&sink->device_buffer_frames,
                          kprt_query_device_frames((AudioComponentInstance)sink->unit),
                          memory_order_relaxed);

    status = AudioOutputUnitStart((AudioComponentInstance)sink->unit);
    if (status != noErr) {
        report_status(out_os_status, status);
        return KPRT_SINK_START_REFUSED;
    }
    atomic_store_explicit(&sink->running, 1, memory_order_relaxed);
    return KPRT_SINK_OK;
}

int32_t kprt_sink_stop(kprt_sink *sink, int32_t *out_os_status)
{
    OSStatus status;

    report_status(out_os_status, 0);
    if (sink == NULL || sink->unit == NULL)
        return KPRT_SINK_BAD_ARGUMENT;
    if (!atomic_load_explicit(&sink->running, memory_order_relaxed))
        return KPRT_SINK_OK;

    /* `AudioOutputUnitStop` does not return until the unit has stopped rendering, which is what
     * makes the quiescence `kprt_ring_flush` requires provable rather than hoped for. The engine's
     * seek path depends on it: it stops the device before it clears the ring, because a device still
     * pulling from a ring being cleared would play a mixture of the old position and the new one
     * (defect D25). */
    status = AudioOutputUnitStop((AudioComponentInstance)sink->unit);
    if (status != noErr) {
        report_status(out_os_status, status);
        return KPRT_SINK_STOP_REFUSED;
    }
    atomic_store_explicit(&sink->running, 0, memory_order_relaxed);
    return KPRT_SINK_OK;
}

int32_t kprt_sink_set_paused(kprt_sink *sink, int32_t paused, int32_t *out_os_status)
{
    /* Stopping the unit keeps the device open, so nothing buffered is lost and resuming is quick.
     * That is why this is not `stop` plus `start`: those are the seek path and this is not. */
    if (paused != 0)
        return kprt_sink_stop(sink, out_os_status);
    return kprt_sink_start(sink, out_os_status);
}

#if defined(KPRT_TESTING)
static int32_t kprt_test_teardown_active = 0;
static int32_t kprt_test_teardown_stop_ok = 1;
static int32_t kprt_test_teardown_uninitialize_ok = 1;
static int32_t kprt_test_teardown_dispose_ok = 1;

void kprt_test_set_teardown_verdicts(int32_t active,
                                     int32_t stop_ok,
                                     int32_t uninitialize_ok,
                                     int32_t dispose_ok)
{
    kprt_test_teardown_active = active;
    kprt_test_teardown_stop_ok = stop_ok;
    kprt_test_teardown_uninitialize_ok = uninitialize_ok;
    kprt_test_teardown_dispose_ok = dispose_ok;
}
#endif

int32_t kprt_sink_destroy(kprt_sink *sink)
{
    kprt_ring *ring;

    if (sink == NULL)
        return KPRT_SINK_OK;

    if (sink->unit != NULL) {
        AudioComponentInstance instance = (AudioComponentInstance)sink->unit;
        int quiesced = 1;
#if defined(KPRT_TESTING)
        if (kprt_test_teardown_active) {
            /* The host suite's `unit` is a fabricated pointer, so the real calls below would be
             * undefined behaviour. The verdicts are supplied instead, and the ordering, the
             * bookkeeping and the fail-closed branch under them are the real code. */
            if (atomic_load_explicit(&sink->running, memory_order_relaxed) &&
                !kprt_test_teardown_stop_ok)
                quiesced = 0;
            if (sink->initialized && !kprt_test_teardown_uninitialize_ok)
                quiesced = 0;
            if (!kprt_test_teardown_dispose_ok)
                quiesced = 0;
        } else {
#endif
        (void)AudioUnitRemovePropertyListenerWithUserData(instance, kAudioUnitProperty_StreamFormat,
                                                          kprt_format_listener, sink);
        (void)AudioUnitRemovePropertyListenerWithUserData(instance,
                                                          kAudioUnitProperty_MaximumFramesPerSlice,
                                                          kprt_format_listener, sink);
        if (atomic_load_explicit(&sink->running, memory_order_relaxed) &&
            AudioOutputUnitStop(instance) != noErr)
            quiesced = 0;
        if (sink->initialized && AudioUnitUninitialize(instance) != noErr)
            quiesced = 0;
        if (AudioComponentInstanceDispose(instance) != noErr)
            quiesced = 0;
#if defined(KPRT_TESTING)
        }
#endif
        if (!quiesced) {
            /* One of the teardown steps refused, so nothing here PROVES the callback is out. Free
             * the ring or the sink now and a still-running render reads freed memory. Fail closed:
             * leak both deliberately, keep the ring pointer published so a live callback keeps
             * reading valid storage, and tell the caller the teardown is unproven. */
            return KPRT_SINK_TEARDOWN_UNPROVEN;
        }
        sink->unit = NULL;
    }
    atomic_store_explicit(&sink->running, 0, memory_order_relaxed);
    sink->initialized = 0;

    /* Only now. The callback is out and cannot be entered again, because the unit it was installed
     * on no longer exists, so clearing and freeing the ring cannot race a render. Doing this in the
     * other order is the classic use-after-free in an audio teardown. */
    ring = atomic_load_explicit(&sink->ring, memory_order_relaxed);
    atomic_store_explicit(&sink->ring, (kprt_ring *)NULL, memory_order_release);
    if (ring != NULL && sink->owns_ring)
        kprt_ring_destroy(ring);
    sink->owns_ring = 0;

    free(sink);
    return KPRT_SINK_OK;
}

void kprt_sink_set_output_latency_nanos(kprt_sink *sink, int64_t nanos)
{
    if (sink == NULL)
        return;
    if (nanos < 0)
        nanos = 0;
    if (nanos > KPRT_MAX_OUTPUT_LATENCY_NANOS)
        nanos = KPRT_MAX_OUTPUT_LATENCY_NANOS;
    atomic_store_explicit(&sink->output_latency_nanos, nanos, memory_order_relaxed);
}

void kprt_sink_read_stats(const kprt_sink *sink, kprt_sink_stats *out)
{
    if (out == NULL)
        return;
    memset(out, 0, sizeof(*out));
    if (sink == NULL)
        return;
    out->callbacks = atomic_load_explicit(&sink->callbacks, memory_order_relaxed);
    out->estimated_anchors = atomic_load_explicit(&sink->estimated_anchors, memory_order_relaxed);
    out->zero_filled_callbacks =
        atomic_load_explicit(&sink->zero_filled_callbacks, memory_order_relaxed);
    out->worst_callback_nanos =
        atomic_load_explicit(&sink->worst_callback_nanos, memory_order_relaxed);
    out->last_deadline_nanos =
        atomic_load_explicit(&sink->last_deadline_nanos, memory_order_relaxed);
    out->running = atomic_load_explicit(&sink->running, memory_order_relaxed);
    out->has_ring = atomic_load_explicit(&sink->ring, memory_order_acquire) != NULL ? 1 : 0;
    out->device_buffer_frames =
        atomic_load_explicit(&sink->device_buffer_frames, memory_order_relaxed);
}

#endif /* macOS or iOS */
