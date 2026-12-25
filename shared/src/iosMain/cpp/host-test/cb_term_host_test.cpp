// cb_term host test: compiles cb_term.cpp + vendored libvterm on the
// build host (no iOS SDK needed) and checks ANSI color / bold-highbright /
// wide char / bell / title / OSC 9;4 / DSR response / scrollback / modes.
// Run by the macOS CI job; also runnable locally with cc/c++.
#include "cb_term.h"
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
static std::string kb_out;
static int bell_count=0, push_count=0, osc_cmd=-1;
static std::string osc_payload, title;
static int cursor_row=-1,cursor_col=-1;
static std::vector<std::string> pushed;
static void on_damage(void*,int,int,int,int){}
static int on_moverect(void*,int,int,int,int,int,int,int,int){return 0;}
static void on_cursor(void*,int r,int c,int,int,int){cursor_row=r;cursor_col=c;}
static void on_prop_bool(void*,int,int){}
static void on_prop_int(void*,int,int){}
static void on_prop_str(void*,int prop,const char* v){ if(prop==4) title=v; }
static void on_prop_color(void*,int,int,int,int){}
static void on_bell(void*){bell_count++;}
static int on_push(void*,int cols,const CbTermCell* cells,int n,int){
  push_count++; std::string line;
  for(int i=0;i<n;i++) for(int j=0;j<cells[i].char_count;j++) line+=(char)cells[i].chars[j];
  pushed.push_back(line); (void)cols; return 1;
}
static int on_pop(void*,int,CbTermCell*){return 0;}
static void on_clear(void*){}
static void on_kb(void*,const uint8_t* d,int len){kb_out.append((const char*)d,len);}
static int on_osc(void*,int cmd,const char* p,int,int){osc_cmd=cmd;osc_payload=p;return cmd==9?1:0;}
int main(){
  CbTermCallbacks cb{}; cb.damage=on_damage; cb.moverect=on_moverect; cb.move_cursor=on_cursor;
  cb.set_term_prop_bool=on_prop_bool; cb.set_term_prop_int=on_prop_int; cb.set_term_prop_string=on_prop_str;
  cb.set_term_prop_color=on_prop_color; cb.bell=on_bell; cb.sb_pushline=on_push; cb.sb_popline=on_pop;
  cb.sb_clear=on_clear; cb.keyboard_output=on_kb; cb.osc=on_osc;
  void* t=cb_term_create(&cb,nullptr,4,20);
  if(!t){printf("FAIL create\n");return 1;}
  uint32_t palette[16]={0xFF000000,0xFFCD0000,0xFF00CD00,0xFFCDCD00,0xFF0000EE,0xFFCD00CD,0xFF00CDCD,0xFFE5E5E5,0xFF7F7F7F,0xFFFF0000,0xFF00FF00,0xFFFFFF00,0xFF5C5CFF,0xFFFF00FF,0xFF00FFFF,0xFFFFFFFF};
  cb_term_set_palette_colors(t,palette,16);
  cb_term_set_default_colors(t,0xFFD0D0D0,0xFF000000);
  cb_term_set_bold_highbright(t,1);
  const char* s="\x1b[31mR\x1b[1;32mG\x1b[0m plain \xe4\xb8\xad\xe6\x96\x87\r\nline2\x07\x1b]0;MyTitle\x07\x1b]9;4;1;50\x07";
  cb_term_write_input(t,(const uint8_t*)s,strlen(s));
  CbTermCell cell;
  int w=cb_term_get_cell(t,0,0,&cell);
  printf("cell00 w=%d ch=%c fg=%d,%d,%d\n",w,(char)cell.chars[0],cell.fg_red,cell.fg_green,cell.fg_blue);
  if(w!=1||cell.chars[0]!='R'||cell.fg_red!=0xCD){printf("FAIL red\n");return 1;}
  cb_term_get_cell(t,0,1,&cell);
  printf("cell01 ch=%c fg=%d,%d,%d bold=%d\n",(char)cell.chars[0],cell.fg_red,cell.fg_green,cell.fg_blue,cell.bold);
  if(cell.fg_green!=0xFF){printf("FAIL bold-highbright green\n");return 1;}
  // wide char at col 8? "RG plain " = 9 cols, CJK at 9
  w=cb_term_get_cell(t,0,9,&cell);
  printf("cell09 w=%d ch=%04x count=%d\n",w,cell.chars[0],cell.char_count);
  if(w!=2){printf("FAIL wide\n");return 1;}
  w=cb_term_get_cell(t,0,10,&cell);
  if(w!=0){printf("FAIL placeholder w=%d\n",w);return 1;}
  printf("bell=%d title=%s osc=%d payload=%s cursor=%d,%d modes=%d\n",bell_count,title.c_str(),osc_cmd,osc_payload.c_str(),cursor_row,cursor_col,cb_term_get_modes(t));
  if(bell_count<1||title!="MyTitle"||osc_cmd!=9||osc_payload!="4;1;50"){printf("FAIL bell/title/osc\n");return 1;}
  // DSR query -> keyboard output
  const char* dsr="\x1b[6n"; cb_term_write_input(t,(const uint8_t*)dsr,strlen(dsr));
  printf("kb_out len=%zu bytes=%02x %02x\n",kb_out.size(),(uint8_t)kb_out[0],(uint8_t)kb_out[1]);
  if(kb_out.empty()||kb_out[0]!=0x1b){printf("FAIL dsr\n");return 1;}
  // scrollback: feed many lines
  for(int i=0;i<10;i++){ char buf[32]; snprintf(buf,sizeof buf,"scroll-%d\r\n",i); cb_term_write_input(t,(const uint8_t*)buf,strlen(buf)); }
  printf("push_count=%d first=%s\n",push_count,pushed.empty()?"":pushed[0].c_str());
  if(push_count==0){printf("FAIL scrollback\n");return 1;}
  // alt screen + bracketed paste modes
  const char* alt="\x1b[?1049h\x1b[?2004h\x1b[?1h"; cb_term_write_input(t,(const uint8_t*)alt,strlen(alt));
  int modes=cb_term_get_modes(t); printf("modes=%d\n",modes);
  if(!(modes&1)||!(modes&2)||!(modes&4)){printf("FAIL modes\n");return 1;}
  cb_term_resize(t,10,40);
  cb_term_destroy(t);
  printf("CB-TERM-HOST-TEST-OK\n");
  return 0;
}
