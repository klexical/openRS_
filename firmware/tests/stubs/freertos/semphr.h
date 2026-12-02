#pragma once
#include "freertos/FreeRTOS.h"
// Host stub (firmware/tests only). Functions, not comma expressions, so a call used as a statement compiles under gcc's
// -Werror=unused-value (#650).
#define xSemaphoreCreateMutex() ((SemaphoreHandle_t)1)
static inline BaseType_t xSemaphoreTake(SemaphoreHandle_t m, TickType_t t) { (void)m; (void)t; return pdTRUE; }
#ifdef HOST_SEM_GIVE_HOOK
// A test that defines HOST_SEM_GIVE_HOOK is called at every release of the mutex: the point where, on the adapter,
// the receive path can run between two holds of the state mutex (test_dm_press.c, #694).
void host_sem_give(void);
static inline BaseType_t xSemaphoreGive(SemaphoreHandle_t m) { (void)m; host_sem_give(); return pdTRUE; }
#else
static inline BaseType_t xSemaphoreGive(SemaphoreHandle_t m) { (void)m; return pdTRUE; }
#endif
