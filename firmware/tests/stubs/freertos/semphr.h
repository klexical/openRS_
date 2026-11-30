#pragma once
#include "freertos/FreeRTOS.h"
// Host stub (firmware/tests only). Functions, not comma expressions, so a call used as a statement compiles under gcc's
// -Werror=unused-value (#650).
#define xSemaphoreCreateMutex() ((SemaphoreHandle_t)1)
static inline BaseType_t xSemaphoreTake(SemaphoreHandle_t m, TickType_t t) { (void)m; (void)t; return pdTRUE; }
static inline BaseType_t xSemaphoreGive(SemaphoreHandle_t m) { (void)m; return pdTRUE; }
