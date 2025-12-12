package com.example.story;

public class ResourceLoader {
    public static String loadIndex() {
                // Minimal HTML/JS (plain, no CSS) to interact with backend using a Java 17 text block.
                        return """
                                        <!DOCTYPE html>
                                        <html lang='en'>
                                        <head>
                                            <meta charset='UTF-8'/>
                                            <title>Interactive Life Story</title>
                                            <style>
                                                :root { font-family: system-ui, Arial, sans-serif; color-scheme: light dark; }
                                                body { margin:0; background:linear-gradient(135deg,#2c3e50,#4b6584); color:#fff; min-height:100vh; display:flex; flex-direction:column; }
                                                header { padding:1rem 1.5rem; background:rgba(0,0,0,.3); backdrop-filter:blur(4px); }
                                                h1 { margin:0; font-size:1.4rem; letter-spacing:.5px; }
                                                main { flex:1; display:grid; grid-template-columns:1fr 340px; gap:1rem; padding:1rem 1.25rem 2.5rem; }
                                                #gif-area { border:2px dashed rgba(255,255,255,.4); border-radius:12px; display:flex; align-items:center; justify-content:center; font-size:1rem; min-height:220px; background:rgba(255,255,255,.08); }
                                                #panel { background:rgba(255,255,255,.08); border-radius:14px; padding:1rem 1.1rem 1.3rem; display:flex; flex-direction:column; gap:.85rem; box-shadow:0 4px 12px rgba(0,0,0,.3); }
                                                #story-text { line-height:1.4; font-size:.98rem; }
                                                .range-pill { display:inline-block; padding:.25rem .55rem; border-radius:999px; background:#2ecc71; font-size:.72rem; letter-spacing:.5px; font-weight:600; }
                                                .alt-range { background:#e74c3c; }
                                                .controls { display:flex; gap:.5rem; flex-wrap:wrap; }
                                                button, .subChoice { cursor:pointer; border:none; border-radius:8px; background:#3498db; color:#fff; padding:.55rem .9rem; font-size:.8rem; font-weight:600; letter-spacing:.3px; transition:background .25s, transform .15s; }
                                                button:hover, .subChoice:hover { background:#1d74a8; }
                                                button:active, .subChoice:active { transform:translateY(2px); }
                                                .secondary { background:#9b59b6; }
                                                .secondary:hover { background:#80409a; }
                                                #guess-box { display:flex; gap:.5rem; align-items:center; }
                                                input[type=number] { width:90px; padding:.45rem .5rem; border-radius:8px; border:1px solid rgba(255,255,255,.3); background:rgba(0,0,0,.3); color:#fff; font-size:.85rem; }
                                                #log { max-height:300px; overflow:auto; font-size:.7rem; line-height:1.25; background:rgba(0,0,0,.35); border-radius:10px; padding:.6rem .7rem; }
                                                #log b { color:#f1c40f; }
                                                #crime-choices { display:flex; gap:.4rem; flex-wrap:wrap; }
                                                footer { position:fixed; inset:auto 0 0 0; padding:.5rem .9rem; font-size:.65rem; background:rgba(0,0,0,.35); text-align:center; letter-spacing:.5px; }
                                                .success { color:#2ecc71; }
                                                .fail { color:#ff7675; }
                                                .fade { animation:fade .6s ease; }
                                                @keyframes fade { from {opacity:0; transform:translateY(4px);} to {opacity:1; transform:translateY(0);} }
                                                @media (max-width:900px){ main { grid-template-columns:1fr; } #log{order:3;} }
                                            </style>
                                        </head>
                                        <body>
                                            <header><h1>Interactive Life Story • Guess the Fate</h1></header>
                                            <main>
                                                <div id='gif-area'>GIF / Image Placeholder</div>
                                                <div id='panel' class='fade'>
                                                    <div id='story-text'></div>
                                                    <div id='crime-choices' style='display:none;'></div>
                                                    <div id='guess-box'>
                                                        <label for='guess'>Your Guess (1-100):</label>
                                                        <input id='guess' type='number' min='1' max='100' />
                                                        <button id='submitBtn'>Submit</button>
                                                        <button id='nextBtn' class='secondary' style='display:none;'>Next ▶</button>
                                                    </div>
                                                    <div id='hints'></div>
                                                    <div id='result'></div>
                                                    <details open>
                                                        <summary style='cursor:pointer;font-size:.75rem;opacity:.8;'>Life Path Log</summary>
                                                        <div id='log'></div>
                                                    </details>
                                                </div>
                                            </main>
                                            <footer>All outcomes are fictional • Adjust ranges or narrative in source code.</footer>
                                            <script>
                                                const scenarios = [
                                                    { id:1, label:'Birth', text:'You are about to enter the world. Guess a number. If it falls in the healthy birth range you start strong.', range:[1,40] },
                                                    { id:2, label:'College Enrollment', text:'Entrance exams & applications. Guess within the acceptance range to enroll.', range:[20,60] },
                                                    { id:3, label:'Love Encounter', text:'Meeting the love of your life. Guess within the harmony range to form a lasting bond.', range:[30,70] },
                                                    { id:4, label:'Crime Fork', text:'A dark temptation. Choose a crime path THEN make a guess to see if you succeed or face consequences.', crime:true },
                                                    { id:5, label:'Mafia Threat', text:'A mafia figure threatens your family. Guess inside the persuasion range to defuse.', range:[40,90] }
                                                ];
                                                const crimeOptions = [
                                                    {choice:1, label:'Theft (Easy)', range:[1,50]},
                                                    {choice:2, label:'Theft (Riskier)', range:[1,30]},
                                                    {choice:3, label:'Burglary (Medium)', range:[25,75]},
                                                    {choice:4, label:'Burglary (High Stakes)', range:[40,90]}
                                                ];
                                                let current = 1;
                                                let selectedCrime = null;
                                                const elStory = document.getElementById('story-text');
                                                const elResult = document.getElementById('result');
                                                const elHints = document.getElementById('hints');
                                                const elLog = document.getElementById('log');
                                                const elCrimeChoices = document.getElementById('crime-choices');
                                                const elGuess = document.getElementById('guess');
                                                const elSubmit = document.getElementById('submitBtn');
                                                const elNext = document.getElementById('nextBtn');
                                                const elGif = document.getElementById('gif-area');
                                                function render(){
                                                    const s = scenarios.find(sc=>sc.id===current);
                                                    if(!s){ elStory.innerHTML = '<strong>Story Complete.</strong>'; elSubmit.style.display='none'; elGuess.style.display='none'; return; }
                                                    elResult.textContent = '';
                                                    elGuess.value='';
                                                    elNext.style.display='none';
                                                    selectedCrime = null;
                                                    elStory.innerHTML = `<h3 style="margin:.2rem 0 0;font-size:1.05rem;">${s.label}</h3><p style="margin:.35rem 0 .2rem;">${s.text}</p>`;
                                                    if(s.crime){
                                                        elCrimeChoices.style.display='flex';
                                                        elCrimeChoices.innerHTML = crimeOptions.map(o=>`<button class='subChoice' data-choice='${o.choice}'>${o.label}</button>`).join('');
                                                        elHints.innerHTML = '<em>Select a crime path to reveal its success range hint.</em>';
                                                    } else {
                                                        elCrimeChoices.style.display='none';
                                                        elHints.innerHTML = `<span class='range-pill'>SUCCESS RANGE ${s.range[0]}-${s.range[1]}</span>`;
                                                    }
                                                }
                                                elCrimeChoices.addEventListener('click', e=>{
                                                    const btn = e.target.closest('button[data-choice]');
                                                    if(!btn) return;
                                                    selectedCrime = parseInt(btn.dataset.choice,10);
                                                    crimeOptions.forEach(o=>{
                                                        if(o.choice===selectedCrime) btn.classList.add('secondary');
                                                    });
                                                    const opt = crimeOptions.find(o=>o.choice===selectedCrime);
                                                    elHints.innerHTML = `<span class='range-pill'>${opt.label} RANGE ${opt.range[0]}-${opt.range[1]}</span>`;
                                                });
                                                elSubmit.addEventListener('click', submitGuess);
                                                elGuess.addEventListener('keydown', e=>{ if(e.key==='Enter') submitGuess(); });
                                                function submitGuess(){
                                                    const guess = parseInt(elGuess.value,10);
                                                    if(isNaN(guess) || guess<1 || guess>100){
                                                        elResult.innerHTML = '<span class="fail">Enter a valid number 1-100.</span>'; return; }
                                                    const params = new URLSearchParams({scenario:current, guess});
                                                    if(current===4){
                                                        if(!selectedCrime){ elResult.innerHTML='<span class="fail">Select a crime path first.</span>'; return; }
                                                        params.append('choice', selectedCrime);
                                                    }
                                                    fetch('/checkChoice?'+params.toString())
                                                        .then(r=>r.json())
                                                        .then(data=>{
                                                            const cls = data.result==='success' ? 'success':'fail';
                                                            const range = data.range.min + '-' + data.range.max;
                                                            elResult.innerHTML = `<div class='fade'><strong class='${cls}'>${data.result.toUpperCase()}</strong> • guess ${data.guess} vs range ${range}<br/><small>${data.message}</small></div>`;
                                                            elGif.innerHTML = data.result==='success' ? 'SUCCESS GIF placeholder' : 'FAILURE GIF placeholder';
                                                            elLog.innerHTML = `<div><b>Scenario ${current}</b>: ${data.lifeEvent} <span style='opacity:.6'>(guess ${data.guess})</span></div>` + elLog.innerHTML;
                                                            if(current < scenarios[scenarios.length-1].id){
                                                                elNext.style.display='inline-block';
                                                            } else {
                                                                elNext.style.display='none';
                                                            }
                                                        }).catch(err=>{
                                                            console.error(err); elResult.textContent='Error contacting server.';
                                                        });
                                                }
                                                elNext.addEventListener('click', ()=>{ current++; render(); });
                                                render();
                                            </script>
                                        </body>
                                        </html>
                                        """;
    }
}
