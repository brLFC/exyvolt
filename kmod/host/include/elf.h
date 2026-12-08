/* Supplements Android's elf.h with definitions expected from glibc by kernel host tools (modpost). */
#pragma once
#include_next <elf.h>

/* On Android these expand via ELF_ST_*, which modpost redefines, causing circular macro expansion. */
#undef ELF_ST_BIND
#undef ELF_ST_TYPE
#undef ELF32_ST_BIND
#undef ELF32_ST_TYPE
#undef ELF64_ST_BIND
#undef ELF64_ST_TYPE
#define ELF32_ST_BIND(v) (((unsigned char)(v)) >> 4)
#define ELF32_ST_TYPE(v) ((v) & 0xf)
#define ELF64_ST_BIND(v) ELF32_ST_BIND(v)
#define ELF64_ST_TYPE(v) ELF32_ST_TYPE(v)

/* 32-bit ARM relocations: only need to be defined so modpost compiles. */
#ifndef R_ARM_PC24
#define R_ARM_PC24 1
#endif
#ifndef R_ARM_ABS32
#define R_ARM_ABS32 2
#endif
#ifndef R_ARM_REL32
#define R_ARM_REL32 3
#endif
#ifndef R_ARM_THM_CALL
#define R_ARM_THM_CALL 10
#endif
#ifndef R_ARM_CALL
#define R_ARM_CALL 28
#endif
#ifndef R_ARM_JUMP24
#define R_ARM_JUMP24 29
#endif
#ifndef R_ARM_THM_JUMP24
#define R_ARM_THM_JUMP24 30
#endif
#ifndef R_ARM_MOVW_ABS_NC
#define R_ARM_MOVW_ABS_NC 43
#endif
#ifndef R_ARM_MOVT_ABS
#define R_ARM_MOVT_ABS 44
#endif
#ifndef R_ARM_THM_MOVW_ABS_NC
#define R_ARM_THM_MOVW_ABS_NC 47
#endif
#ifndef R_ARM_THM_MOVT_ABS
#define R_ARM_THM_MOVT_ABS 48
#endif
#ifndef R_ARM_THM_JUMP19
#define R_ARM_THM_JUMP19 51
#endif
