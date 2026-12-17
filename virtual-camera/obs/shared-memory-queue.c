#include <windows.h>
#include <stdlib.h>
#include <strsafe.h>
#include "shared-memory-queue.h"
#include "tiny-nv12-scale.h"

#define VIDEO_NAME L"LensLinkCameraVideo_v1"

enum queue_type {
	SHARED_QUEUE_TYPE_VIDEO,
};

struct queue_header {
	volatile uint32_t write_idx;
	volatile uint32_t read_idx;
	volatile uint32_t state;

	uint32_t offsets[3];

	uint32_t type;

	uint32_t cx;
	uint32_t cy;
	uint64_t interval;

	uint32_t reserved[8];
};

struct video_queue {
	HANDLE handle;
	bool ready_to_read;
	struct queue_header *header;
	uint64_t *ts[3];
	uint8_t *frame[3];
	long last_inc;
	int dup_counter;
	bool is_writer;
};

#define ALIGN_SIZE(size, align) size = (((size) + (align - 1)) & (~(align - 1)))
#define FRAME_HEADER_SIZE 32
#define LENS_WIDTH 1920
#define LENS_HEIGHT 1080
#define SLOT_BYTES (LENS_WIDTH * LENS_HEIGHT * 3 / 2 + FRAME_HEADER_SIZE)
#define MAPPING_BYTES (96 + 3 * SLOT_BYTES)

// Windows Camera Frame Server runs in another session. The installer grants the
// service read access to this fixed-size file and the installing user write access.
static HANDLE open_frame_file(bool write)
{
	wchar_t path[MAX_PATH];
	DWORD n = GetEnvironmentVariableW(L"ProgramW6432", path, MAX_PATH);
	if (!n)
		n = GetEnvironmentVariableW(L"ProgramFiles", path, MAX_PATH);
	if (!n || n >= MAX_PATH || FAILED(StringCchCatW(path, MAX_PATH, L"\\LensLink\\frames.bin")))
		return INVALID_HANDLE_VALUE;
	return CreateFileW(path, write ? GENERIC_READ | GENERIC_WRITE : GENERIC_READ,
		FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_EXISTING, FILE_ATTRIBUTE_TEMPORARY, NULL);
}

video_queue_t *video_queue_create(uint32_t cx, uint32_t cy, uint64_t interval)
{
	struct video_queue vq = {0};
	struct video_queue *pvq;
	DWORD frame_size = cx * cy * 3 / 2;
	uint32_t offset_frame[3];
	DWORD size;
	if (cx != LENS_WIDTH || cy != LENS_HEIGHT || interval != 333333)
		return NULL;

	size = sizeof(struct queue_header);

	ALIGN_SIZE(size, 32);

	offset_frame[0] = size;
	size += frame_size + FRAME_HEADER_SIZE;
	ALIGN_SIZE(size, 32);

	offset_frame[1] = size;
	size += frame_size + FRAME_HEADER_SIZE;
	ALIGN_SIZE(size, 32);

	offset_frame[2] = size;
	size += frame_size + FRAME_HEADER_SIZE;
	ALIGN_SIZE(size, 32);

	struct queue_header header = {0};

	header.state = SHARED_QUEUE_STATE_STARTING;
	header.cx = cx;
	header.cy = cy;
	header.interval = interval;
	vq.is_writer = true;

	for (size_t i = 0; i < 3; i++) {
		uint32_t off = offset_frame[i];
		header.offsets[i] = off;
	}

	/* fail if already in use */
	vq.handle = OpenFileMappingW(FILE_MAP_READ, false, VIDEO_NAME);
	if (vq.handle) {
		CloseHandle(vq.handle);
		return NULL;
	}

	HANDLE file = open_frame_file(true);
	if (file != INVALID_HANDLE_VALUE) {
		vq.handle = CreateFileMappingW(file, NULL, PAGE_READWRITE, 0, size, NULL);
		CloseHandle(file);
	} else {
		vq.handle = CreateFileMappingW(INVALID_HANDLE_VALUE, NULL, PAGE_READWRITE, 0, size, VIDEO_NAME);
	}
	if (!vq.handle) {
		return NULL;
	}
	if (file == INVALID_HANDLE_VALUE && GetLastError() == ERROR_ALREADY_EXISTS) {
		CloseHandle(vq.handle);
		return NULL;
	}

	vq.header = (struct queue_header *)MapViewOfFile(vq.handle, FILE_MAP_ALL_ACCESS, 0, 0, 0);
	if (!vq.header) {
		CloseHandle(vq.handle);
		return NULL;
	}
	memcpy(vq.header, &header, sizeof(header));

	for (size_t i = 0; i < 3; i++) {
		uint32_t off = offset_frame[i];
		vq.ts[i] = (uint64_t *)(((uint8_t *)vq.header) + off);
		vq.frame[i] = ((uint8_t *)vq.header) + off + FRAME_HEADER_SIZE;
	}
	pvq = malloc(sizeof(vq));
	if (!pvq) {
		UnmapViewOfFile(vq.header);
		CloseHandle(vq.handle);
		return NULL;
	}
	memcpy(pvq, &vq, sizeof(vq));
	return pvq;
}

video_queue_t *video_queue_open()
{
	struct video_queue vq = {0};

	vq.handle = OpenFileMappingW(FILE_MAP_READ, false, VIDEO_NAME);
	if (!vq.handle) {
		HANDLE file = open_frame_file(false);
		if (file == INVALID_HANDLE_VALUE)
			return NULL;
		vq.handle = CreateFileMappingW(file, NULL, PAGE_READONLY, 0, MAPPING_BYTES, NULL);
		CloseHandle(file);
		if (!vq.handle)
			return NULL;
	}

	vq.header = (struct queue_header *)MapViewOfFile(vq.handle, FILE_MAP_READ, 0, 0, MAPPING_BYTES);
	if (!vq.header) {
		CloseHandle(vq.handle);
		return NULL;
	}

	struct video_queue *pvq = malloc(sizeof(vq));
	if (!pvq) {
		UnmapViewOfFile(vq.header);
		CloseHandle(vq.handle);
		return NULL;
	}
	memcpy(pvq, &vq, sizeof(vq));
	return pvq;
}

void video_queue_close(video_queue_t *vq)
{
	if (!vq) {
		return;
	}
	if (vq->is_writer) {
		vq->header->state = SHARED_QUEUE_STATE_STOPPING;
		MemoryBarrier();
		memset((uint8_t *)vq->header + 96, 0, 3 * SLOT_BYTES);
	}

	UnmapViewOfFile(vq->header);
	CloseHandle(vq->handle);
	free(vq);
}

void video_queue_get_info(video_queue_t *vq, uint32_t *cx, uint32_t *cy, uint64_t *interval)
{
	struct queue_header *qh = vq->header;
	*cx = qh->cx;
	*cy = qh->cy;
	*interval = qh->interval;
}

#define get_idx(inc) ((unsigned long)inc % 3)

void video_queue_write(video_queue_t *vq, uint8_t **data, uint32_t *linesize, uint64_t timestamp)
{
	struct queue_header *qh = vq->header;
	long inc = InterlockedIncrement((volatile LONG *)&qh->write_idx);

	unsigned long idx = get_idx(inc);
	size_t size = linesize[0] * qh->cy;

	*vq->ts[idx] = timestamp;
	memcpy(vq->frame[idx], data[0], size);
	memcpy(vq->frame[idx] + size, data[1], size / 2);

	InterlockedExchange((volatile LONG *)&qh->read_idx, inc);
	qh->state = SHARED_QUEUE_STATE_READY;
}

enum queue_state video_queue_state(video_queue_t *vq)
{
	if (!vq) {
		return SHARED_QUEUE_STATE_INVALID;
	}

	enum queue_state state = (enum queue_state)vq->header->state;
	if (!vq->ready_to_read && state == SHARED_QUEUE_STATE_READY) {
		if (vq->header->cx != LENS_WIDTH || vq->header->cy != LENS_HEIGHT)
			return SHARED_QUEUE_STATE_STOPPING;
		for (size_t i = 0; i < 3; i++) {
			size_t off = vq->header->offsets[i];
			if (off != 96 + i * SLOT_BYTES)
				return SHARED_QUEUE_STATE_STOPPING;
			vq->ts[i] = (uint64_t *)(((uint8_t *)vq->header) + off);
			vq->frame[i] = ((uint8_t *)vq->header) + off + FRAME_HEADER_SIZE;
		}
		vq->ready_to_read = true;
	}

	return state;
}

bool video_queue_read(video_queue_t *vq, nv12_scale_t *scale, void *dst, uint64_t *ts)
{
	struct queue_header *qh = vq->header;
	long inc = qh->read_idx;

	if (qh->state == SHARED_QUEUE_STATE_STOPPING) {
		return false;
	}

	if (inc == vq->last_inc) {
		if (++vq->dup_counter >= 10) {
			return false;
		}
	} else {
		vq->dup_counter = 0;
		vq->last_inc = inc;
	}

	unsigned long idx = get_idx(inc);

	*ts = *vq->ts[idx];
	if (GetTickCount64() - *ts > 500)
		return false;

	nv12_do_scale(scale, dst, vq->frame[idx]);
	MemoryBarrier();
	return (uint32_t)(qh->write_idx - (uint32_t)inc) < 3;
}

