#include <stdint.h>
#include <stddef.h>

typedef struct SessionHandle SessionHandle;

typedef struct {
    void (*on_connected)(void* user_data);
    void (*on_data)(void* user_data, const uint8_t* data, size_t len);
    void (*on_error)(void* user_data, const char* msg);
    void (*on_closed)(void* user_data);
    void* user_data;
} RusshCallbacks;

SessionHandle* russh_connect(
    const char* host,
    int port,
    const char* user,
    const char* password,
    RusshCallbacks callbacks,
    int cols,
    int rows
);

void russh_write(SessionHandle* ptr, const uint8_t* data, size_t len);
void russh_resize(SessionHandle* ptr, int cols, int rows);
void russh_close(SessionHandle* ptr);
