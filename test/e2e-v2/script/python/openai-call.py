# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import os
import socketserver
from http.server import BaseHTTPRequestHandler
from openai import OpenAI

client = OpenAI(
    timeout=120.0,
)

# Each request calls all of these models.
MODELS = os.environ.get("OPENAI_MODELS", "gpt-4.1-mini").split(",")

class AIRequestHandler(BaseHTTPRequestHandler):

    def do_GET(self):
        try:
            for model in MODELS:
                response = client.chat.completions.create(
                    model=model,
                    messages=[{"role": "user", "content": "Tell me a joke."}]
                )
            content = response.choices[0].message.content
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(f'{{"response": "{content}"}}'.encode('utf-8'))
        except Exception as e:
            self.send_response(500)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(f'{{"error": "{str(e)}"}}'.encode('utf-8'))

    def do_POST(self):
        self.do_GET()

PORT = 9091

if __name__ == '__main__':
    with socketserver.TCPServer(("", PORT), AIRequestHandler) as httpd:
        print(f"serving at port {PORT}")
        httpd.serve_forever()